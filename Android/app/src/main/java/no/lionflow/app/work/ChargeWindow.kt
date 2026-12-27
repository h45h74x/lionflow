package no.lionflow.app.work

import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import no.lionflow.app.LionFlowApp
import no.lionflow.app.api.CommandResult
import no.lionflow.app.data.AppSettings
import no.lionflow.app.model.ChargeTimes
import no.lionflow.app.model.VehicleStatus
import java.util.Calendar
import java.util.concurrent.TimeUnit

/**
 * "Only charge between" set times: one window, or two (e.g. cheap hours at midday and at night), each every day,
 * Monday to Friday or at the weekend. The car's own
 * delayed start is set to the start of the next window, so it begins by itself. LionFlow stops charging when a
 * window ends (and sets the car's start to the next window), and starts it if the car is plugged in during a
 * window but waiting (it would otherwise wait for its start time).
 */
object ChargeWindow {
    private const val K_STATE = "chargeWindowState"   // "<what>,<time of last try>,<tries>"
    private const val RETRY_MS = 5 * 60_000L
    private const val MAX_TRIES = 3
    @Volatile private var sending = false

    fun minutesNow(): Int = Calendar.getInstance().let { it.get(Calendar.HOUR_OF_DAY) * 60 + it.get(Calendar.MINUTE) }

    /** Today, 1 = Monday … 7 = Sunday. */
    fun dayNow(): Int = (Calendar.getInstance().get(Calendar.DAY_OF_WEEK) + 5) % 7 + 1

    /** True when [min] (minutes after midnight) is inside the window; a window over midnight is fine. */
    fun inside(min: Int, from: Int, to: Int): Boolean = ChargeTimes.inside(min, from, to)

    /** The charging times in use (empty when the option is off). */
    fun windows(s: AppSettings): List<ChargeTimes.Window> =
        if (!s.chargeWindowOn) emptyList()
        else listOfNotNull(ChargeTimes.Window(s.chargeWindowFrom, s.chargeWindowTo, s.chargeWindowDays),
            if (s.chargeWindow2On) ChargeTimes.Window(s.chargeWindow2From, s.chargeWindow2To, s.chargeWindow2Days) else null)

    /** True when charging is allowed now: the option is off, or the time is inside one of the windows. */
    fun allowedNow(s: AppSettings): Boolean = !s.chargeWindowOn || ChargeTimes.inside(minutesNow(), dayNow(), windows(s))

    /** Sets the car's delayed charge to start at the next window's start (or back to normal when turned off). */
    suspend fun applyToCar(app: LionFlowApp): CommandResult? {
        if (!app.remote.isSetUp) return null
        val s = app.settings.value
        app.settings.setRaw(K_STATE, "")
        val start = if (s.chargeWindowOn) ChargeTimes.nextStart(minutesNow(), dayNow(), windows(s)) else s.chargeWindowFrom
        val r = app.remote.charging(!s.chargeWindowOn, start / 60, start % 60)
        fun hm(m: Int) = "%02d:%02d".format(m / 60, m % 60)
        app.remote.addLog("charging window ${if (s.chargeWindowOn) "on " + windows(s).joinToString(" + ") { hm(it.from) + "–" + hm(it.to) } + ", car starts at " + hm(start) else "off"} → ${if (r is CommandResult.Failed) r.reason else "sent"}")
        schedule(app)
        return r
    }

    /** Wakes LionFlow just after each window opens and just after it closes, to check on the car. */
    fun schedule(app: LionFlowApp) {
        val wm = WorkManager.getInstance(app)
        val s = app.settings.value
        val ws = windows(s)
        val names = listOf("window_start" to "window_end", "window2_start" to "window2_end")
        val now = minutesNow()
        // The jobs below can be held back for hours by a sleeping phone; this alarm may wake it, for the next one due.
        val nextEvent = ws.filter { it.from != it.to }.flatMap { w ->
            listOf(ChargeTimes.minutesUntilStart(now, dayNow(), w) + 3L, ChargeTimes.minutesUntil(now, w.to) + 1L) }.minOrNull()
        if (nextEvent == null) ChargeWindowAlarm.cancel(app) else ChargeWindowAlarm.schedule(app, nextEvent)
        names.forEachIndexed { i, (startName, endName) ->
            val w = ws.getOrNull(i)
            if (w == null) { wm.cancelUniqueWork(startName); wm.cancelUniqueWork(endName); return@forEachIndexed }
            listOf(startName to ChargeTimes.minutesUntil(now, w.from) + 3L, endName to ChargeTimes.minutesUntil(now, w.to) + 1L).forEach { (name, delay) ->
                wm.enqueueUniqueWork(name, ExistingWorkPolicy.REPLACE,
                    OneTimeWorkRequestBuilder<StatusWorker>().setInitialDelay(delay, TimeUnit.MINUTES)
                        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build())
            }
        }
    }

    /** Called on every background status check. Returns a short message when it acted, else null. */
    suspend fun check(app: LionFlowApp, st: VehicleStatus): String? {
        val s = app.settings.value
        val held = ChargeLimit.heldAtLimit(app, st)   // first, so it is also cleared on unplugging when the times are off
        if (!s.chargeWindowOn || !app.remote.isSetUp || sending) return null
        val now = minutesNow()
        val ws = windows(s)
        val day = dayNow()
        val inWindow = ChargeTimes.inside(now, day, ws)
        val overLimit = s.chargeLimitOn && ((st.batteryPct ?: 0.0) >= s.chargeLimitPct - 1 || held)
        val what = when {
            st.isCharging && !inWindow -> "stop"
            inWindow && st.plugged && !st.isCharging && st.chargingStatus != "Finished" && !overLimit && (st.batteryPct ?: 0.0) < 99 -> "start"
            else -> { app.settings.setRaw(K_STATE, ""); return null }
        }
        val p = app.settings.raw(K_STATE).split(",")
        val tries = if (p.getOrNull(0) == what) p.getOrNull(2)?.toIntOrNull() ?: 0 else 0
        val last = if (p.getOrNull(0) == what) p.getOrNull(1)?.toLongOrNull() ?: 0L else 0L
        if (tries >= MAX_TRIES || System.currentTimeMillis() - last < RETRY_MS) return null
        sending = true
        try {
            // The car's start time is always the next window's start: after a stop it waits for that by itself.
            val next = ChargeTimes.nextStart(now, day, ws)
            val h = next / 60; val m = next % 60
            val r = app.remote.charging(what == "start", h, m)
            app.settings.setRaw(K_STATE, "$what,${System.currentTimeMillis()},${tries + 1}")
            app.remote.addLog("charging window: $what (try ${tries + 1}) → ${if (r is CommandResult.Failed) r.reason else "sent"}")
            if (r is CommandResult.Failed) return if (tries + 1 >= MAX_TRIES) "Couldn't ${if (what == "stop") "stop" else "start"} charging: ${r.reason}" else null
            return if (tries > 0) null else if (what == "stop") "Charging stopped: outside your charging times. It starts again at ${no.lionflow.app.ui.l10n.TimeFmt.hm(h, m)}."
                else "Charging started: you plugged in during your charging times."
        } finally { sending = false }
    }
}

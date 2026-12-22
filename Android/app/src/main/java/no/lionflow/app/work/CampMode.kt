package no.lionflow.app.work

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import no.lionflow.app.LionFlowApp
import no.lionflow.app.MainActivity
import no.lionflow.app.R
import no.lionflow.app.api.CommandResult
import no.lionflow.app.model.ChargePower
import java.util.concurrent.TimeUnit

/**
 * Camp mode: keeps the cabin heated or cooled for hours while the car is parked (like Tesla's camp mode).
 * The car stops remote pre-heating by itself after 10–45 minutes, so LionFlow checks the car every few minutes
 * and starts it again. It ends by itself when the battery reaches the user's limit or the car is driven.
 */
object CampMode {
    private const val K_ON = "campOn"
    private const val K_MIN = "campMinPct"
    private const val K_LAST = "campLastSend"
    private const val K_FAILS = "campFails"
    private const val K_REMIND = "campRemind"
    private const val K_PCT = "campPct"
    private const val WORK = "camp_mode"
    private const val CHECK_MIN = 5L
    private const val RESEND_MS = 6 * 60_000L
    /** After a start the car didn't take, the next try comes this soon: the try has usually woken the car. */
    private const val RETRY_MS = 90_000L
    const val NOTIFY_ID = 9
    /** The hourly "camp mode is on" reminder, apart from the message when it ends. */
    const val REMIND_ID = 10
    private const val REMIND_MS = 60 * 60_000L

    fun isOn(app: LionFlowApp) = app.settings.raw(K_ON) == "1"
    fun minPct(app: LionFlowApp) = app.settings.raw(K_MIN).toIntOrNull() ?: 70
    fun setMinPct(app: LionFlowApp, pct: Int) = app.settings.setRaw(K_MIN, pct.coerceIn(10, 80).toString())

    /** Turns camp mode on and checks the car right away. */
    fun start(app: LionFlowApp) {
        app.settings.setRaw(K_ON, "1")
        app.settings.setRaw(K_LAST, "0")
        app.settings.setRaw(K_FAILS, "0")
        app.settings.setRaw(K_REMIND, System.currentTimeMillis().toString())
        app.remote.addLog("camp mode: on (ends at ${minPct(app)} %)")
        schedule(app, 0)
    }

    /** Turns camp mode off. With [stopClimate], pre-heating is stopped too. */
    suspend fun stop(app: LionFlowApp, why: String, stopClimate: Boolean) {
        app.settings.setRaw(K_ON, "0")
        WorkManager.getInstance(app).cancelUniqueWork(WORK)
        NotificationManagerCompat.from(app).cancel(REMIND_ID)
        app.remote.addLog("camp mode: off ($why)")
        if (stopClimate && app.remote.isSetUp) {
            val vehicle = app.api.cachedVehicle()
            val programs = try { vehicle?.let { app.api.readStatus(it).programsJson() } } catch (_: Exception) { null }
            if (programs != null) app.remote.preconditioning(false, programs)
        }
    }

    private fun schedule(app: LionFlowApp, delayMin: Long) {
        WorkManager.getInstance(app).enqueueUniqueWork(WORK, ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<CampWorker>().setInitialDelay(delayMin, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build())
    }

    /** A notification to show: [id] is [NOTIFY_ID] when camp mode ended, [REMIND_ID] for the hourly reminder. */
    data class Note(val id: Int, val text: String)

    /** One check. Returns a message when camp mode ended or something went wrong, or the hourly reminder that it is on. */
    suspend fun tick(app: LionFlowApp): Note? = check(app)?.let { Note(NOTIFY_ID, it) } ?: reminder(app)

    /** Once an hour while camp mode is on: that it is still on, the battery's level and where it ends. */
    private fun reminder(app: LionFlowApp): Note? {
        if (!isOn(app) || no.lionflow.app.bluetooth.CarSources.selected() != null) return null // HOOK: silent while paused
        val now = System.currentTimeMillis()
        val last = app.settings.raw(K_REMIND).toLongOrNull() ?: 0L
        if (now - last < REMIND_MS) return null
        app.settings.setRaw(K_REMIND, now.toString())
        val pct = app.settings.raw(K_PCT).toDoubleOrNull()?.toInt()
        val text = if (pct != null) no.lionflow.app.ui.l10n.tr("Camp mode is on: the battery is at {0} %, it ends at {1} %.").replace("{0}", "$pct").replace("{1}", "${minPct(app)}")
            else no.lionflow.app.ui.l10n.tr("Camp mode is on: it ends at {0} %.").replace("{0}", "${minPct(app)}")
        return Note(REMIND_ID, text)
    }

    private suspend fun check(app: LionFlowApp): String? {
        if (!isOn(app)) return null
        if (!app.api.isSignedIn || !app.remote.isSetUp) { stop(app, "no remote control", false); return "Camp mode ended: remote control is not set up." }
        val vehicle = app.api.cachedVehicle() ?: run {
            // HOOK: a selected Bluetooth car hides the online car; camp mode waits for it instead of ending.
            if (no.lionflow.app.bluetooth.CarSources.selected() != null) schedule(app, CHECK_MIN) else stop(app, "no car", false)
            return null
        }
        val st = try { ChargePower.record(app.api.readStatus(vehicle)) } catch (e: Exception) {
            app.remote.addLog("camp mode: status failed (${e.message})"); schedule(app, CHECK_MIN); return null
        }
        if (st.moving || st.ignition == "Drive" || st.ignition == "StartUp") {
            stop(app, "car is driving", false); return "Camp mode ended: the car is being driven."
        }
        val min = minPct(app)
        val pct = st.batteryPct
        if (pct != null) app.settings.setRaw(K_PCT, pct.toString())
        if (pct != null && pct <= min) {
            stop(app, "battery ${pct.toInt()} %", true)
            return "Camp mode ended: the battery is at ${pct.toInt()} % (your limit is $min %)."
        }
        val now = System.currentTimeMillis()
        val last = app.settings.raw(K_LAST).toLongOrNull() ?: 0L
        if (!st.preconditioningOn && now - last > RESEND_MS) {
            app.settings.setRaw(K_LAST, now.toString())
            val r = app.remote.preconditioning(true, st.programsJson())
            val fails = if (r is CommandResult.Failed) (app.settings.raw(K_FAILS).toIntOrNull() ?: 0) + 1 else 0
            app.settings.setRaw(K_FAILS, fails.toString())
            app.remote.addLog("camp mode: pre-heating again at ${pct?.toInt()} % → ${if (r is CommandResult.Failed) r.reason else "sent"}")
            app.remote.disconnect()
            if (r is CommandResult.Failed && fails >= 3) {
                stop(app, "car didn't respond", false)
                return "Camp mode ended: the car didn't accept pre-heating (${r.reason})."
            }
            if (r is CommandResult.Failed) {
                // That try has usually woken the car (the first one often goes out while it is still waking up):
                // try again in about 2 minutes instead of after a whole round.
                app.settings.setRaw(K_LAST, (System.currentTimeMillis() - RESEND_MS + RETRY_MS).toString())
                schedule(app, 2)
                return null
            }
        }
        schedule(app, CHECK_MIN)
        return null
    }
}

class CampWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as LionFlowApp
        CampMode.tick(app)?.let { notify(it.id, it.text) }
        return Result.success()
    }

    private fun notify(id: Int, text: String) {
        val ctx = applicationContext
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val pi = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(ctx, LionFlowApp.CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(no.lionflow.app.ui.l10n.tr("Camp mode"))
            .setContentText(no.lionflow.app.ui.l10n.tr(text))
            .setStyle(NotificationCompat.BigTextStyle().bigText(no.lionflow.app.ui.l10n.tr(text)))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        try { NotificationManagerCompat.from(ctx).notify(id, n) } catch (_: SecurityException) {}
    }
}

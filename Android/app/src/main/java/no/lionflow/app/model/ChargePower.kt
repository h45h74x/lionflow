package no.lionflow.app.model

import android.content.Context
import android.content.SharedPreferences
import no.lionflow.app.api.objects
import no.lionflow.app.data.SettingsStore
import org.json.JSONArray
import java.util.Locale

/**
 * Charging power in kW. The car only reports "km of range per hour", so LionFlow works it out:
 *  - measured: energy in the battery between two car reports (4–40 min apart) ÷ time between them
 *  - estimated (until there are two reports): energy still needed ÷ time left reported by the car
 */
object ChargePower {
    /** Minutes left and the % they lead to: to LionFlow's limit when one is set and still ahead, otherwise the car's own time to full. */
    fun timeLeft(st: VehicleStatus): Pair<Int, Int?>? {
        val rem = st.remainingMinutes ?: return null
        val s = settings?.value
        val soc = st.batteryPct
        if (s != null && s.chargeLimitOn && soc != null && soc < s.chargeLimitPct && soc < 100)
            return Pair((rem * (s.chargeLimitPct - soc) / (100 - soc)).toInt().coerceAtLeast(1), s.chargeLimitPct)
        return Pair(rem, null)
    }
    fun leftText(st: VehicleStatus): String? = timeLeft(st)?.let { (m, pct) ->
        " · ${m / 60} h ${m % 60} min left" + (pct?.let { " to $it %" } ?: "")
    }

    data class Reading(val kw: Double, val measured: Boolean)

    private var prefs: SharedPreferences? = null
    private var settings: SettingsStore? = null

    private var vin = ""
    private fun k(name: String) = if (vin.isEmpty()) name else "${name}_$vin"

    fun init(ctx: Context, s: SettingsStore, currentVin: String?) {
        prefs = ctx.getSharedPreferences("charge_samples", Context.MODE_PRIVATE)
        settings = s
        vin = currentVin.orEmpty()
        val p = prefs!!
        if (vin.isNotEmpty() && !p.contains(k("kmPerPct")) && p.contains("kmPerPct")) p.edit().putFloat(k("kmPerPct"), p.getFloat(k("kmPerPct"), 0f)).remove("kmPerPct").apply()
    }

    fun setVin(v: String) { vin = v }
    internal fun store(): SharedPreferences? = prefs
    internal fun key(name: String) = k(name)

    /**
     * Usable battery size: the user's setting, else what the car reports (or works out from energy left and %),
     * else a default for the car type (plug-in hybrids ~11.5 kWh, electric E-5008 73 kWh).
     */
    fun usableKwh(st: VehicleStatus): Double =
        settings?.value?.batteryKwh?.takeIf { it > 0 }
            ?: st.capacityKwh?.takeIf { it > 1 }
            ?: st.residualKwh?.let { r -> st.batteryPct?.takeIf { it >= 10 }?.let { r / (it / 100.0) } }?.takeIf { it in 5.0..150.0 }
            ?: if (st.energyType == "Hybrid") 11.5 else 73.0

    private fun energyIn(st: VehicleStatus): Double? =
        st.residualKwh ?: st.batteryPct?.let { it / 100.0 * usableKwh(st) }

    /**
     * Call on every fresh car report. Fixes a missing/0 range and remembers charging samples.
     * Returns the status to use.
     */
    /** The last car reports, one line each, for the log (to see how the battery level moved). */
    /**
     * The scheduled start, when LionFlow knows it is turned on. The car reports its start time also when the
     * timer is turned off (in the car or in MyPeugeot), and the API has no on/off for it. So it is on when LionFlow
     * turned it on, or when the car started charging at that time; off when LionFlow turned it off, or when the car
     * started charging at another time. A car that is plugged in and not charging may as well be waiting for a
     * charger that waits for power, so that alone says nothing.
     */
    fun scheduledStart(st: VehicleStatus): Pair<Int, Int>? {
        val h = st.nextDelayedHour ?: return null
        val m = st.nextDelayedMinute ?: 0
        val p = prefs ?: return null
        learnStartMode(p, st, h, m)
        return if (p.getString(k("startMode"), "") == "delayed") h to m else null
    }

    /** Learns from when charging starts: between the last report without charging and this one. */
    private fun learnStartMode(p: SharedPreferences, st: VehicleStatus, h: Int, m: Int) {
        val at = st.updatedAtMillis ?: return
        val last = p.getLong(k("modeSeenAt"), 0L)
        if (at <= last) return
        val wasCharging = p.getBoolean(k("modeSeenCharging"), true)
        val e = p.edit().putLong(k("modeSeenAt"), at).putBoolean(k("modeSeenCharging"), st.isCharging)
        // A start or stop LionFlow sent since the last report explains the change itself: what was sent stands
        // (else turning the timer off and charging past its time, unseen until the next read, turned it back on).
        val sentSince = p.getLong(k("startModeAt"), 0L) >= last
        // Fast (DC) charging doesn't wait for the timer, so it says nothing about it.
        if (st.isCharging && !wasCharging && !sentSince && st.chargingMode != "Quick" && at - last < 36 * 3_600_000L) {
            val start = nextAt(last, h, m)
            e.putString(k("startMode"), if (start <= at + 5 * 60_000L) "delayed" else "immediate")
        }
        e.apply()
    }

    /** The first time it is h:m on the phone's clock after [from]. */
    private fun nextAt(from: Long, h: Int, m: Int): Long {
        val c = java.util.Calendar.getInstance().apply {
            timeInMillis = from
            set(java.util.Calendar.HOUR_OF_DAY, h); set(java.util.Calendar.MINUTE, m)
            set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
        }
        if (c.timeInMillis <= from) c.add(java.util.Calendar.DAY_OF_MONTH, 1)
        return c.timeInMillis
    }

    fun rememberStartMode(immediate: Boolean) {
        prefs?.edit()?.putString(k("startMode"), if (immediate) "immediate" else "delayed")
            ?.putLong(k("startModeAt"), System.currentTimeMillis())?.apply()
    }

    /**
     * "Always charge right away": whether to start charging now. The car can turn its own scheduled start back on
     * (set in the car or in the brand's app), so a plugged-in car may wait for it. Once each time the car is plugged
     * in (two tries, five minutes apart), never after LionFlow itself stopped charging while it was plugged in, and
     * not when it is full, at the charge limit or pre-heating. [tried] is called when a try is sent.
     */
    fun rightAwayDue(st: VehicleStatus, limitPct: Int?, now: Long = System.currentTimeMillis()): Boolean {
        val p = prefs ?: return false
        if (!st.plugged) { p.edit().remove(k("nowSession")).apply(); return false }
        val parts = p.getString(k("nowSession"), "")!!.split(",")
        val since = parts.getOrNull(0)?.toLongOrNull() ?: now.also { p.edit().putString(k("nowSession"), "$now,0,0").apply() }
        val tries = parts.getOrNull(1)?.toIntOrNull() ?: 0
        val last = parts.getOrNull(2)?.toLongOrNull() ?: 0L
        val bat = st.batteryPct ?: 100.0
        val waiting = !st.isCharging && !st.preconditioningOn && st.chargingStatus != "Finished" && bat < 99 &&
            (limitPct == null || bat < limitPct - 1)
        val stoppedByLionFlow = p.getString(k("startMode"), "") == "delayed" && p.getLong(k("startModeAt"), 0L) >= since - 60_000L
        val fresh = now - (st.updatedAtMillis ?: 0L) < 30 * 60_000L
        return waiting && fresh && tries < 2 && now - last >= 5 * 60_000L && !stoppedByLionFlow
    }

    fun rightAwayTried(now: Long = System.currentTimeMillis()) {
        val p = prefs ?: return
        val parts = p.getString(k("nowSession"), "")!!.split(",")
        val since = parts.getOrNull(0)?.toLongOrNull() ?: now
        val tries = parts.getOrNull(1)?.toIntOrNull() ?: 0
        p.edit().putString(k("nowSession"), "$since,${tries + 1},$now").apply()
    }

    fun history(): List<String> = prefs?.getString(k("hist"), "")?.split("\n")?.filter { it.isNotBlank() }.orEmpty()

    private fun remember(p: android.content.SharedPreferences, st: VehicleStatus, carLevel: Double? = st.batteryPct) {
        val t = java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.US).format(java.util.Date(st.updatedAtMillis ?: System.currentTimeMillis()))
        val car = if (carLevel != null && carLevel.toInt() != st.batteryPct?.toInt()) " (car says ${carLevel.toInt()})" else ""
        val line = "$t level=${st.batteryPct?.toInt()}$car residual=${st.residualKwh?.let { String.format(java.util.Locale.US, "%.1f", it) }} " +
            "status=${st.chargingStatus} type=${st.chargeType} plugged=${st.plugged} preheat=${st.preconditioningOn}"
        val old = history()
        if (old.firstOrNull()?.substringAfter(" ")?.substringAfter(" ") == line.substringAfter(" ").substringAfter(" ")) return
        p.edit().putString(k("hist"), (listOf(line) + old).take(30).joinToString("\n")).apply()
    }

    /**
     * Some cars without a sunroof report one that is open ("RoofWindow": Open) all the time. A car that has one reports
     * it closed now and then, so the sunroof only counts once this car has been seen reporting it closed.
     */
    private fun fixRoof(st: VehicleStatus): VehicleStatus {
        val p = prefs ?: return st
        val roof = st.raw.optJSONObject("doorsState")?.optJSONArray("opening")?.objects().orEmpty()
            .filter { it.optString("identifier").equals("RoofWindow", ignoreCase = true) }
        if (roof.any { it.optString("state") == "Closed" } && !p.getBoolean(k("roofSeen"), false)) p.edit().putBoolean(k("roofSeen"), true).apply()
        if (p.getBoolean(k("roofSeen"), false)) return st
        val doors = st.openDoors.filterNot { it.equals("RoofWindow", ignoreCase = true) }
        return if (doors.size == st.openDoors.size) st else st.copy(openDoors = doors)
    }

    /**
     * Some cars (early e-208 and Corsa-e) report a battery size and energy left far below the real ones. When the
     * user has entered the battery size and the car reports clearly less, the user's size wins and the energy left
     * is worked out from the battery %, so charging power, charged kWh and battery health are not scaled down.
     */
    /**
     * What the car's own trip energy is multiplied by: the battery size set in Settings over the size the car reports,
     * when the car reports clearly less (the same rule as for the status), else 1.
     */
    fun tripEnergyScale(st: VehicleStatus?): Double {
        val own = settings?.value?.batteryKwh?.takeIf { it > 0 } ?: return 1.0
        if (st == null || st.energyType == "Fuel") return 1.0
        val cap = VehicleStatus.reportedCapacityKwh(st.raw) ?: return 1.0
        return if (cap < own * 0.85) own / cap else 1.0
    }

    private fun fixCapacity(st: VehicleStatus): VehicleStatus {
        val own = settings?.value?.batteryKwh?.takeIf { it > 0 } ?: return st
        val cap = st.capacityKwh ?: return st
        if (st.energyType == "Fuel" || cap >= own * 0.85) return st
        return st.copy(capacityKwh = own, residualKwh = st.batteryPct?.let { it / 100.0 * own })
    }

    fun record(raw: VehicleStatus): VehicleStatus {
        val st = applyPendingPrograms(fixRange(fixRoof(fixCapacity(raw))))
        try { ChargeLog.observe(st) } catch (_: Exception) { }
        try { CarTrips.observe(st) } catch (_: Exception) { }
        val p = prefs ?: return st
        remember(p, st, raw.batteryPct)
        if (!st.isCharging) { p.edit().remove(k("s")).apply(); return st }
        val t = st.energyAtMillis ?: st.updatedAtMillis ?: return st
        val e = energyIn(st) ?: return st
        val arr = load()
        if (arr.isNotEmpty() && arr.last().first == t) return st
        val keep = (arr + (t to e)).filter { t - it.first <= 45 * 60_000L }.takeLast(12)
        p.edit().putString(k("s"), JSONArray(keep.map { JSONArray().put(it.first).put(it.second) }).toString()).apply()
        return st
    }

    // ---------------- pre-heating schedules just sent ----------------

    private fun key(p: Program) = listOf(p.days.sorted().joinToString(","), p.hour, p.minute, p.enabled).joinToString("|")

    /** Remember schedules sent to the car; Peugeot's status can show the old ones for a while. */
    fun setPendingPrograms(list: List<Program>) {
        settings?.pendingPrograms = org.json.JSONObject().put("time", System.currentTimeMillis())
            .put("programs", JSONArray(list.map { p ->
                org.json.JSONObject().put("slot", p.slot).put("days", JSONArray(p.days)).put("hour", p.hour).put("minute", p.minute).put("on", p.enabled)
            })).toString()
    }

    fun pendingPrograms(): List<Program>? = try {
        val raw = settings?.pendingPrograms.orEmpty()
        if (raw.isBlank()) null else {
            val j = org.json.JSONObject(raw)
            if (System.currentTimeMillis() - j.getLong("time") > 2 * 3_600_000L) { settings?.pendingPrograms = ""; null }
            else {
                val a = j.getJSONArray("programs")
                (0 until a.length()).map { i ->
                    val o = a.getJSONObject(i); val d = o.getJSONArray("days")
                    Program(o.getInt("slot"), (0 until d.length()).map { d.getString(it) }, o.getInt("hour"), o.getInt("minute"), o.getBoolean("on"))
                }
            }
        }
    } catch (_: Exception) { null }

    /** Until the car's status shows the new schedules, use the ones we sent (so they don't vanish or get overwritten). */
    private fun applyPendingPrograms(st: VehicleStatus): VehicleStatus {
        val pend = pendingPrograms() ?: return st
        val car = st.programs.map { key(it) }.toSet()
        val want = pend.map { key(it) }.toSet()
        if (car == want) { settings?.pendingPrograms = ""; return st }
        // The car's list is still the old one for a while. If it changes to something that is neither the old nor the new list,
        // someone else (another phone, MyPeugeot) edited the schedules: show the car's list instead of ours.
        val raw = org.json.JSONObject(settings?.pendingPrograms.orEmpty())
        val carKey = car.sorted().joinToString(";")
        val base = raw.optString("base", "")
        if (base.isEmpty()) { raw.put("base", carKey); settings?.pendingPrograms = raw.toString() }
        else if (base != carKey) { settings?.pendingPrograms = ""; return st }
        return st.copy(programs = pend)
    }

    /**
     * Peugeot's API sometimes reports 0 km range (often when plugged in or asleep) even with a full battery.
     * Then we use km-per-% learned from the last real reading, or a plain estimate (usable kWh at ~19 kWh/100 km).
     */
    private fun fixRange(st: VehicleStatus): VehicleStatus {
        if (st.energyType == "Fuel") return st
        val p = prefs
        val pct = st.batteryPct ?: return st
        val range = st.rangeKm
        if (range != null && range > 0 && pct >= 5) {
            val perPct = range / pct
            if (perPct in 1.0..10.0) p?.edit()?.putFloat(k("kmPerPct"), perPct.toFloat())?.apply()
            return st
        }
        if (range != null && range > 0) return st
        if (pct < 1) return st
        val learned = p?.getFloat(k("kmPerPct"), 0f)?.toDouble()?.takeIf { it > 0 }
        val perPct = learned ?: (usableKwh(st) / 19.0 * 100.0 / 100.0)
        return st.copy(rangeKm = Math.round(pct * perPct).toDouble(), rangeEstimated = true)
    }

    private fun load(): List<Pair<Long, Double>> = try {
        val a = JSONArray(prefs?.getString(k("s"), "[]") ?: "[]")
        (0 until a.length()).map { a.getJSONArray(it).let { x -> x.getLong(0) to x.getDouble(1) } }
    } catch (_: Exception) { emptyList() }

    fun reading(st: VehicleStatus?): Reading? {
        if (st == null || !st.isCharging) return null
        val max = if (st.chargingMode == "Quick") 250.0 else 23.0
        val samples = load()
        val newest = samples.lastOrNull()
        if (newest != null) {
            val base = samples.lastOrNull { newest.first - it.first in 4 * 60_000L..40 * 60_000L }
            if (base != null) {
                val kw = (newest.second - base.second) / ((newest.first - base.first) / 3_600_000.0)
                if (kw in 0.5..max) return Reading(kw, true)
            }
        }
        val rem = st.remainingMinutes?.takeIf { it > 0 } ?: return null
        val need = if (st.residualKwh != null && st.capacityKwh != null) st.capacityKwh - st.residualKwh
        else st.batteryPct?.let { usableKwh(st) * (100 - it) / 100.0 } ?: return null
        val kw = need / (rem / 60.0)
        return if (kw in 0.5..max) Reading(kw, false) else null
    }

    fun format(r: Reading): String =
        String.format(Locale.US, if (r.kw < 10) "%.1f kW" else "%.0f kW", r.kw) + if (r.measured) "" else " (est.)"

    fun label(st: VehicleStatus?): String? = reading(st)?.let { format(it) }

    /**
     * How fast the car charges, in the unit chosen in Settings: [unit] "kw" (kW), "range" (km/h, or mph with [miles])
     * or "pct" (% per hour). Falls back to what is known: the car reports the range per hour from the start, the
     * power is worked out after a while. Null when neither is known.
     */
    /**
     * The charging power worked out from the range the car says it adds per hour and what a km costs in battery
     * (usable kWh × level ÷ range). The car reports that range from the start, before LionFlow has measured the power.
     */
    fun fromRange(st: VehicleStatus): Reading? {
        val rate = st.chargingRateKmh?.takeIf { it > 0 } ?: return null
        val pct = st.batteryPct?.takeIf { it > 0 } ?: return null
        val km = st.rangeKm?.takeIf { it > 0 } ?: return null
        val kw = rate * usableKwh(st) * pct / 100.0 / km
        val max = if (st.chargingMode == "Quick") 250.0 else 23.0
        return if (kw in 0.5..max) Reading(kw, false) else null
    }

    /** The power: measured, else worked out from the range per hour. */
    fun powerLabel(st: VehicleStatus?): String? {
        if (st == null || !st.isCharging) return null
        return (reading(st) ?: fromRange(st))?.let { format(it) }
    }

    fun speed(st: VehicleStatus?, unit: String, miles: Boolean): String? {
        if (st == null || !st.isCharging) return null
        val r = reading(st) ?: fromRange(st)
        val rate = st.chargingRateKmh?.takeIf { it > 0 }
        fun range(): String? = rate?.let { if (miles) "${Math.round(it * 0.621371)} mph" else "${Math.round(it)} km/h" }
        fun pct(): String? {
            val perHour = r?.let { it.kw / usableKwh(st) * 100 }
                ?: rate?.let { k -> val pct = st.batteryPct; val km = st.rangeKm; if (pct != null && km != null && km > 0 && pct > 0) k * pct / km else null }
            return perHour?.takeIf { it > 0 }?.let { String.format(Locale.US, if (it < 10) "%.1f %%/h" else "%.0f %%/h", it) }
        }
        return when (unit) {
            "range" -> range() ?: r?.let { format(it) }
            "pct" -> pct() ?: r?.let { format(it) } ?: range()
            else -> r?.let { format(it) } ?: range()
        }
    }
}

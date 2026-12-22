package no.lionflow.app.model

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import no.lionflow.app.api.Http
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** One report during a charging session: when, the battery level, and the charging power the car reported (if any). */
data class ChargePoint(val t: Long, val pct: Double, val kw: Double?)

/** A place where you charge: Home or one of up to 5 known chargers. Price per kWh (0 = free). */
data class ChargePlace(
    val id: String,          // "home" or "k1".."k5"
    val name: String,
    val address: String,
    val lat: Double?,
    val lon: Double?,
    val price: Double,       // per kWh, 0 = free
    /** A cheaper price per kWh in some hours of the day (a night rate), or null when the price is the same all day. */
    val offPrice: Double? = null,
    /** The cheaper hours: from and to, in minutes after midnight (may go past midnight: 23:00 to 06:00). */
    val offFrom: Int = 23 * 60,
    val offTo: Int = 6 * 60,
) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("address", address)
        .put("lat", lat ?: JSONObject.NULL).put("lon", lon ?: JSONObject.NULL).put("price", price)
        .apply { offPrice?.let { put("offPrice", it).put("offFrom", offFrom).put("offTo", offTo) } }

    /**
     * The price per kWh of a session from [start] to [end]: with cheaper hours, the two prices mixed by how much of
     * the session fell in them (the car is taken to charge at an even pace).
     */
    fun priceFor(start: Long, end: Long): Double {
        val off = offPrice ?: return price
        val share = ChargeLog.offPeakShare(start, end, offFrom, offTo)
        return share * off + (1 - share) * price
    }

    companion object {
        fun fromJson(j: JSONObject) = ChargePlace(
            j.optString("id"), j.optString("name"), j.optString("address"),
            if (j.isNull("lat")) null else j.optDouble("lat"), if (j.isNull("lon")) null else j.optDouble("lon"),
            j.optDouble("price", 0.0),
            offPrice = if (j.has("offPrice") && !j.isNull("offPrice")) j.optDouble("offPrice").takeIf { !it.isNaN() } else null,
            offFrom = j.optInt("offFrom", 23 * 60), offTo = j.optInt("offTo", 6 * 60),
        )
    }
}

data class PlacesConfig(
    val home: ChargePlace? = null,
    val known: List<ChargePlace> = emptyList(),   // up to 5
    val publicAcPrice: Double = 0.0,              // estimate for unknown AC chargers, 0 = don't estimate
    val publicDcPrice: Double = 0.0,              // estimate for unknown fast chargers
    val currency: String = "kr",
)

/** One charging session, built from the car's own status reports. */
data class ChargeSession(
    val id: Long,
    val start: Long,
    val end: Long,
    val startPct: Double,
    val endPct: Double,
    val kwh: Double,
    val peakKw: Double?,
    val mode: String?,        // Slow (AC) | Quick (DC)
    val lat: Double?,
    val lon: Double?,
    val address: String?,     // looked up from the car's position
    val source: String?,      // charger name/operator if a known public charger is right there
    /** True when [kwh] comes from the energy the car reported in the battery (not from % × battery size). */
    val measured: Boolean = false,
    /** Where it was, set by hand: "home", a known charger's id ("k1" …) or "public". Null: from the car's position. */
    val placeId: String? = null,
    /** The price per kWh, set by hand (a total cost is kept as total ÷ kWh). Null: the place's price. */
    val price: Double? = null,
    /** The car's reports during the session, oldest first: the charging curve. Empty for sessions from before it was kept. */
    val points: List<ChargePoint> = emptyList(),
) {
    val hours: Double get() = (end - start) / 3_600_000.0
    val avgKw: Double? get() = if (hours > 0.05) kwh / hours else null

    fun toJson(): JSONObject = JSONObject().put("id", id).put("start", start).put("end", end)
        .put("startPct", startPct).put("endPct", endPct).put("kwh", kwh)
        .put("peakKw", peakKw ?: JSONObject.NULL).put("mode", mode ?: JSONObject.NULL)
        .put("lat", lat ?: JSONObject.NULL).put("lon", lon ?: JSONObject.NULL)
        .put("address", address ?: JSONObject.NULL).put("source", source ?: JSONObject.NULL).put("measured", measured)
        .apply { placeId?.let { put("place", it) }; price?.let { put("price", it) } }
        .apply { if (points.isNotEmpty()) put("pts", ChargeLog.pointsToJson(points, start)) }

    companion object {
        fun fromJson(j: JSONObject) = ChargeSession(
            j.getLong("id"), j.getLong("start"), j.getLong("end"), j.getDouble("startPct"), j.getDouble("endPct"),
            j.getDouble("kwh"), if (j.isNull("peakKw")) null else j.optDouble("peakKw"),
            if (j.isNull("mode")) null else j.optString("mode"),
            if (j.isNull("lat")) null else j.optDouble("lat"), if (j.isNull("lon")) null else j.optDouble("lon"),
            if (j.isNull("address")) null else j.optString("address"), if (j.isNull("source")) null else j.optString("source"),
            j.optBoolean("measured", false),
            placeId = j.optString("place").ifEmpty { null },
            price = if (j.has("price") && !j.isNull("price")) j.optDouble("price").takeIf { !it.isNaN() } else null,
            points = ChargeLog.pointsFromJson(j.optJSONArray("pts"), j.getLong("start")),
        )

        /**
         * Battery health worked out from charging sessions: how many kWh went into the battery per 100 %, compared
         * with the battery's size when new ([newKwh]). Uses sessions where the car reported the energy in the battery
         * and the level rose by at least 15 %; needs 3 of them. Returns (health %, sessions used), or null.
         * Not an official number: it depends on how exactly the car reports energy and level.
         */
        fun healthEstimate(sessions: List<ChargeSession>, newKwh: Double?): Pair<Double, Int>? {
            if (newKwh == null || newKwh < 5) return null
            // The 20 newest usable sessions, so the figure follows the battery as it ages.
            val caps = sessions.filter { it.measured && it.endPct - it.startPct >= 15 && it.kwh > 0 }
                .sortedByDescending { it.start }
                .map { it.kwh / ((it.endPct - it.startPct) / 100.0) }
                .filter { it in newKwh * 0.5..newKwh * 1.15 }
                .take(20)
            if (caps.size < 3) return null
            val sorted = caps.sorted()
            val median = if (sorted.size % 2 == 1) sorted[sorted.size / 2] else (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) / 2
            return (median / newKwh * 100).coerceAtMost(100.0) to caps.size
        }
    }
}

/** Where a session happened and what it cost. */
data class PlaceMatch(val kind: String, val label: String, val price: Double?)   // kind: home | known | public | unknown

/**
 * Charging log. The car has no charging history API, so LionFlow watches its status reports
 * (app, widget, Android Auto and a background check every ~10 min while charging) and turns
 * "charging started → stopped" into sessions. Everything stays on the phone.
 */
object ChargeLog {
    /** The currencies to pick from for charging and fuel prices. */
    val CURRENCIES = listOf("€", "kr", "£", "$", "CHF", "zł", "Kč", "Ft", "lei")

    private var prefs: SharedPreferences? = null
    private var cacheDir: File? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _sessions = MutableStateFlow<List<ChargeSession>>(emptyList())
    val sessions: StateFlow<List<ChargeSession>> = _sessions

    private val _active = MutableStateFlow<ChargeSession?>(null)
    /** The session in progress (end = last report so far). */
    val active: StateFlow<ChargeSession?> = _active

    private val _places = MutableStateFlow(PlacesConfig())
    val places: StateFlow<PlacesConfig> = _places

    private var vin = ""
    private fun k(name: String) = if (vin.isEmpty()) name else "${name}_$vin"

    fun init(ctx: Context, currentVin: String?) {
        prefs = ctx.getSharedPreferences("charge_log", Context.MODE_PRIVATE)
        cacheDir = ctx.cacheDir
        vin = currentVin.orEmpty()
        // Older versions kept one log; it belongs to the car that was selected then.
        val p = prefs!!
        if (vin.isNotEmpty() && !p.contains(k("sessions")) && p.contains("sessions")) {
            p.edit().putString(k("sessions"), p.getString("sessions", "[]")).remove("sessions")
                .apply { p.getString("active", null)?.let { putString(k("active"), it) } }.remove("active").apply()
        }
        _sessions.value = loadSessions()
        _active.value = loadActive()?.let { activeToSession(it) }
        _places.value = loadPlaces()
        fillAddresses()
    }

    private var realPrefs: SharedPreferences? = null
    private var realVin = ""

    /** Demo mode: use a separate, throw-away store filled with sample data. The real log is untouched. */
    fun enterDemo(ctx: Context, demoVin: String, sessions: List<ChargeSession>, places: PlacesConfig) {
        if (realPrefs == null) { realPrefs = prefs; realVin = vin }
        prefs = ctx.getSharedPreferences("charge_log_demo", Context.MODE_PRIVATE).also { it.edit().clear().commit() }
        vin = demoVin
        save(sessions)
        savePlaces(places)
        _active.value = null
    }

    fun exitDemo() {
        val p = realPrefs ?: return
        prefs = p; vin = realVin; realPrefs = null
        _sessions.value = loadSessions()
        _active.value = loadActive()?.let { activeToSession(it) }
        _places.value = loadPlaces()
    }

    /** Show another car's log. */
    fun setVin(v: String) {
        vin = v
        _sessions.value = loadSessions()
        _active.value = loadActive()?.let { activeToSession(it) }
    }

    private fun fillAddresses() {
        // Fill in any addresses that couldn't be looked up earlier (offline).
        _sessions.value.filter { it.address == null && it.lat != null }.take(3).forEach { lookupAddress(it.id) }
    }

    // ---------------- session detection ----------------

    @Synchronized
    fun observe(st: VehicleStatus) {
        val p = prefs ?: return
        val pct = st.batteryPct ?: return
        val t = st.energyAtMillis ?: st.updatedAtMillis ?: System.currentTimeMillis()
        var a = loadActive()

        // A session left open for over a day (phone off, car asleep) is closed first.
        if (a != null && t - a.getLong("lastT") > 24 * 3_600_000L) { finish(a, null, null); a = null }

        if (st.isCharging) {
            val kw = ChargePower.reading(st)?.takeIf { it.measured }?.kw
            if (a == null) {
                a = JSONObject().put("start", t).put("startPct", pct).put("startKwh", st.residualKwh ?: JSONObject.NULL)
                    .put("lat", st.lat ?: JSONObject.NULL).put("lon", st.lon ?: JSONObject.NULL)
                    .put("mode", st.chargingMode ?: JSONObject.NULL).put("peak", kw ?: JSONObject.NULL)
                    .put("usable", ChargePower.usableKwh(st))
                // Plugged in earlier at a lower level and the charge already ran unseen (a timer): start from there.
                val m = pluggedMark(st, t)
                if (m != null && pct >= m.optDouble("startPct") + 1) {
                    a.put("start", m.getLong("start")).put("startPct", m.getDouble("startPct"))
                        .put("startKwh", if (m.isNull("startKwh")) JSONObject.NULL else m.optDouble("startKwh"))
                }
            } else {
                if (a.isNull("lat") && st.lat != null) a.put("lat", st.lat).put("lon", st.lon)
                if (kw != null && (a.isNull("peak") || kw > a.optDouble("peak"))) a.put("peak", kw)
                if (st.chargingMode == "Quick") a.put("mode", "Quick")
                a.put("usable", ChargePower.usableKwh(st)) // corrected battery size applies to a session already running
            }
            if (t > a.optLong("lastT", 0L) || !a.has("pts")) addPoint(a, t, pct, kw)
            if (t >= a.optLong("lastT", 0L)) a.put("lastT", t).put("lastPct", pct).put("lastKwh", st.residualKwh ?: JSONObject.NULL)
            p.edit().putString(k("active"), a.toString()).remove(k("plugged")).apply()
            _active.value = activeToSession(a)
        } else if (a != null) {
            // A "Failure" report while still plugged in is often a short hiccup: the car goes on charging and the
            // next report says so. The session stays open, so one charge isn't split in two; unplugging, a finished
            // or stopped charge, or a day without charging still closes it.
            if (st.plugged && st.chargingStatus == "Failure") return
            // Charging stopped. If this report shows a higher level (finished while we weren't looking), use it.
            val higher = pct > a.optDouble("lastPct") && t > a.getLong("lastT")
            finish(a, if (higher) pct else null, if (higher) t else null, if (higher) st.residualKwh else null)
            p.edit().remove(k("plugged")).apply()
            if (st.plugged && st.chargingStatus != "Finished") markPlugged(p, st, pct, t)
        } else {
            // Not charging and no session open. A car charging on a timer (at night) is often only seen plugged in
            // and waiting, then finished (or unplugged) at a higher level the next morning: that charge is logged
            // from the plugged-in report to this one.
            val m = pluggedMark(st, t)
            if (m != null && pct >= m.optDouble("startPct") + 1 && (!st.plugged || st.chargingStatus == "Finished")) {
                val s = JSONObject().put("start", m.getLong("start")).put("startPct", m.getDouble("startPct"))
                    .put("startKwh", if (m.isNull("startKwh")) JSONObject.NULL else m.optDouble("startKwh"))
                    .put("lat", if (m.isNull("lat")) (st.lat ?: JSONObject.NULL) else m.optDouble("lat"))
                    .put("lon", if (m.isNull("lon")) (st.lon ?: JSONObject.NULL) else m.optDouble("lon"))
                    .put("mode", JSONObject.NULL).put("peak", JSONObject.NULL)
                    .put("usable", ChargePower.usableKwh(st))
                    .put("lastT", t).put("lastPct", pct).put("lastKwh", st.residualKwh ?: JSONObject.NULL)
                p.edit().remove(k("plugged")).apply()
                finish(s, null, null)
            } else if (!st.plugged) {
                p.edit().remove(k("plugged")).apply()
            } else if (m == null || pct < m.optDouble("startPct")) {
                markPlugged(p, st, pct, t)
            }
        }
    }

    /** Remembers a report of the car plugged in but not charging, the start of a charge LionFlow may not see run. */
    private fun markPlugged(p: SharedPreferences, st: VehicleStatus, pct: Double, t: Long) {
        val m = JSONObject().put("start", t).put("startPct", pct).put("startKwh", st.residualKwh ?: JSONObject.NULL)
            .put("lat", st.lat ?: JSONObject.NULL).put("lon", st.lon ?: JSONObject.NULL)
        p.edit().putString(k("plugged"), m.toString()).apply()
    }

    /** The plugged-in report remembered, when it is from the last day and from where the car is now. */
    private fun pluggedMark(st: VehicleStatus, t: Long): JSONObject? {
        val m = try { prefs?.getString(k("plugged"), null)?.let { JSONObject(it) } } catch (_: Exception) { null } ?: return null
        val age = t - m.optLong("start")
        if (age <= 0 || age > 24 * 3_600_000L) return null
        val la = st.lat; val lo = st.lon
        if (la != null && lo != null && !m.isNull("lat") && !m.isNull("lon") &&
            distanceM(la, lo, m.optDouble("lat"), m.optDouble("lon")) > 200) return null
        return m
    }

    /** Most points kept for a running session; a finished one keeps at most [KEEP_POINTS] (the log holds up to 500). */
    private const val MAX_POINTS = 240
    private const val KEEP_POINTS = 48

    /** Adds a report to the running session's curve ("pts": [time, %, kW or null]). */
    private fun addPoint(a: JSONObject, t: Long, pct: Double, kw: Double?) {
        val pts = a.optJSONArray("pts") ?: JSONArray().also { a.put("pts", it) }
        pts.put(JSONArray().put(t).put(pct).put(kw ?: JSONObject.NULL))
        // A very long session: keep every second point (the first and the newest stay).
        if (pts.length() > MAX_POINTS) {
            val thin = JSONArray()
            for (i in 0 until pts.length()) if (i % 2 == 0 || i == pts.length() - 1) thin.put(pts.get(i))
            a.put("pts", thin)
        }
    }

    private fun activePoints(a: JSONObject): List<ChargePoint> {
        val pts = a.optJSONArray("pts") ?: return emptyList()
        return (0 until pts.length()).mapNotNull { i ->
            val e = pts.optJSONArray(i) ?: return@mapNotNull null
            ChargePoint(e.optLong(0), e.optDouble(1), if (e.isNull(2)) null else e.optDouble(2).takeIf { !it.isNaN() })
        }
    }

    /** At most [max] points, spread evenly over the session; the first and the last always stay. */
    fun thinPoints(points: List<ChargePoint>, max: Int = KEEP_POINTS): List<ChargePoint> {
        if (points.size <= max || max < 2) return points
        val step = (points.size - 1).toDouble() / (max - 1)
        return (0 until max).map { points[Math.round(it * step).toInt().coerceIn(0, points.size - 1)] }.distinct()
    }

    /** A session's curve as kept with it: [minutes after the start, %, kW or null]. */
    fun pointsToJson(points: List<ChargePoint>, start: Long): JSONArray {
        val out = JSONArray()
        points.forEach { pt ->
            out.put(JSONArray().put(((pt.t - start) / 60_000.0).let { Math.round(it * 10) / 10.0 })
                .put(Math.round(pt.pct * 10) / 10.0).put(pt.kw?.let { Math.round(it * 10) / 10.0 } ?: JSONObject.NULL))
        }
        return out
    }

    fun pointsFromJson(arr: JSONArray?, start: Long): List<ChargePoint> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val e = arr.optJSONArray(i) ?: return@mapNotNull null
            val min = e.optDouble(0); val pct = e.optDouble(1)
            if (min.isNaN() || pct.isNaN()) return@mapNotNull null
            ChargePoint(start + Math.round(min * 60_000), pct, if (e.isNull(2)) null else e.optDouble(2).takeIf { !it.isNaN() })
        }
    }

    private fun finish(a: JSONObject, endPct: Double?, endT: Long?, endKwh: Double? = null) {
        val p = prefs ?: return
        p.edit().remove(k("active")).apply()
        _active.value = null
        val s = activeToSession(a, endPct, endT, endKwh).let { it.copy(points = thinPoints(it.points)) }
        if (s.kwh < 0.3 || s.end - s.start < 2 * 60_000L && s.endPct - s.startPct < 1) return
        val list = (listOf(s) + loadSessions()).take(500)
        save(list)
        lookupAddress(s.id)
    }

    private fun activeToSession(a: JSONObject, endPct: Double? = null, endT: Long? = null, endKwh: Double? = null): ChargeSession {
        val startPct = a.getDouble("startPct")
        val lastPct = endPct ?: a.optDouble("lastPct", startPct)
        val startKwh = if (a.isNull("startKwh")) null else a.optDouble("startKwh")
        val lastKwh = endKwh ?: if (a.isNull("lastKwh")) null else a.optDouble("lastKwh")
        val usable = a.optDouble("usable", 73.0)
        val kwh = if (startKwh != null && lastKwh != null && lastKwh > startKwh) lastKwh - startKwh
        else ((lastPct - startPct) / 100.0 * usable).coerceAtLeast(0.0)
        val lat = if (a.isNull("lat")) null else a.optDouble("lat")
        val lon = if (a.isNull("lon")) null else a.optDouble("lon")
        val near = if (lat != null && lon != null) nearbyCharger(lat, lon) else null
        return ChargeSession(
            id = a.getLong("start"), start = a.getLong("start"), end = endT ?: a.optLong("lastT", a.getLong("start")),
            startPct = startPct, endPct = lastPct, kwh = kwh,
            peakKw = if (a.isNull("peak")) null else a.optDouble("peak"),
            mode = if (a.isNull("mode")) null else a.optString("mode"),
            lat = lat, lon = lon, address = null, source = near,
            measured = startKwh != null && lastKwh != null && lastKwh > startKwh,
            points = activePoints(a).let { pts ->
                // Finished at a higher level than last seen: that report ends the curve.
                if (endPct != null && endT != null && pts.isNotEmpty() && endT > pts.last().t) pts + ChargePoint(endT, endPct, null) else pts
            },
        )
    }

    // ---------------- places ----------------

    fun match(s: ChargeSession, cfg: PlacesConfig = _places.value): PlaceMatch {
        val m = place(s, cfg)
        // A price set by hand on the session wins over the place's.
        return if (s.price != null) m.copy(price = s.price) else m
    }

    private fun place(s: ChargeSession, cfg: PlacesConfig): PlaceMatch {
        // Set by hand on the session: Home, one of the known chargers, or "somewhere else".
        when (val id = s.placeId) {
            null -> {}
            "home" -> cfg.home?.let { h -> return PlaceMatch("home", "Home", h.priceFor(s.start, s.end)) }
            "public" -> return away(s, cfg)
            else -> cfg.known.firstOrNull { it.id == id }?.let { k -> return PlaceMatch("known", k.name.ifBlank { "Known charger" }, k.priceFor(s.start, s.end)) }
        }
        val lat = s.lat; val lon = s.lon
        if (lat != null && lon != null) {
            cfg.home?.let { h -> if (h.lat != null && h.lon != null && distanceM(lat, lon, h.lat, h.lon) <= 50) return PlaceMatch("home", "Home", h.priceFor(s.start, s.end)) }
            cfg.known.forEach { k -> if (k.lat != null && k.lon != null && distanceM(lat, lon, k.lat, k.lon) <= 75) return PlaceMatch("known", k.name.ifBlank { "Known charger" }, k.priceFor(s.start, s.end)) }
        }
        return away(s, cfg)
    }

    /** Not at home or a known charger: the public price estimate, if one is set. */
    private fun away(s: ChargeSession, cfg: PlacesConfig): PlaceMatch {
        val dc = s.mode == "Quick"
        val price = (if (dc) cfg.publicDcPrice else cfg.publicAcPrice).takeIf { it > 0 }
        val label = s.source ?: s.address ?: if (s.lat == null) "Unknown place" else "Away"
        return PlaceMatch(if (s.lat == null) "unknown" else "public", label, price)
    }

    /**
     * How much of [start]..[end] falls in the daily hours [fromMin]..[toMin] (minutes after midnight, the phone's
     * time; the hours may go past midnight), from 0 to 1. Looked at in 5-minute steps.
     */
    fun offPeakShare(start: Long, end: Long, fromMin: Int, toMin: Int, zone: java.util.TimeZone = java.util.TimeZone.getDefault()): Double {
        if (fromMin == toMin) return 0.0
        val cal = java.util.Calendar.getInstance(zone)
        fun inside(t: Long): Boolean {
            cal.timeInMillis = t
            val m = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
            return if (fromMin < toMin) m in fromMin until toMin else m >= fromMin || m < toMin
        }
        if (end <= start) return if (inside(start)) 1.0 else 0.0
        val step = maxOf(5 * 60_000L, (end - start) / 5000)
        var n = 0; var hit = 0
        var t = start + step / 2
        while (t < end) { n++; if (inside(t)) hit++; t += step }
        if (n == 0) return if (inside(start + (end - start) / 2)) 1.0 else 0.0
        return hit.toDouble() / n
    }

    /** Sets where a session was and its price by hand ([placeId] or [price] null: worked out as usual). */
    fun edit(id: Long, placeId: String?, price: Double?) =
        save(loadSessions().map { if (it.id == id) it.copy(placeId = placeId, price = price) else it })

    fun savePlaces(cfg: PlacesConfig) {
        _places.value = cfg
        prefs?.edit()?.putString("places", JSONObject()
            .put("home", cfg.home?.toJson() ?: JSONObject.NULL)
            .put("known", JSONArray(cfg.known.map { it.toJson() }))
            .put("publicAc", cfg.publicAcPrice).put("publicDc", cfg.publicDcPrice).put("currency", cfg.currency)
            .toString())?.apply()
    }

    private fun loadPlaces(): PlacesConfig = try {
        val j = JSONObject(prefs?.getString("places", null) ?: return PlacesConfig())
        val ka = j.optJSONArray("known") ?: JSONArray()
        PlacesConfig(
            home = j.optJSONObject("home")?.let { ChargePlace.fromJson(it) },
            known = (0 until ka.length()).map { ChargePlace.fromJson(ka.getJSONObject(it)) },
            publicAcPrice = j.optDouble("publicAc", 0.0), publicDcPrice = j.optDouble("publicDc", 0.0),
            currency = j.optString("currency", "kr"),
        )
    } catch (_: Exception) { PlacesConfig() }

    // ---------------- battery health estimate ----------------

    /**
     * The sessions the health estimate is worked out from: those after the last reset. Changing the battery size
     * (in Settings, or what the car reports) resets it by itself, since older sessions were counted with the old size.
     */
    fun healthSessions(newKwh: Double?): List<ChargeSession> {
        val p = prefs ?: return sessions.value
        val kwh = newKwh ?: return sessions.value
        val was = p.getFloat(k("healthKwh"), 0f).toDouble()
        if (was == 0.0) p.edit().putFloat(k("healthKwh"), kwh.toFloat()).apply()
        else if (Math.abs(was - kwh) > 0.5) p.edit().putFloat(k("healthKwh"), kwh.toFloat()).putLong(k("healthFrom"), System.currentTimeMillis()).apply()
        val from = p.getLong(k("healthFrom"), 0L)
        return sessions.value.filter { it.start >= from }
    }

    /** Starts the health estimate over from the next charging sessions. */
    fun resetHealth() {
        prefs?.edit()?.putLong(k("healthFrom"), System.currentTimeMillis())?.apply()
        healthReset.value = System.currentTimeMillis()
    }

    /** Changes when the health estimate is started over, so the screens showing it update. */
    val healthReset = MutableStateFlow(0L)

    // ---------------- storage ----------------

    private fun loadSessions(): List<ChargeSession> = try {
        val a = JSONArray(prefs?.getString(k("sessions"), "[]") ?: "[]")
        (0 until a.length()).map { ChargeSession.fromJson(a.getJSONObject(it)) }
    } catch (_: Exception) { emptyList() }

    private fun loadActive(): JSONObject? = try { prefs?.getString(k("active"), null)?.let { JSONObject(it) } } catch (_: Exception) { null }

    @Synchronized
    private fun save(list: List<ChargeSession>) {
        _sessions.value = list
        prefs?.edit()?.putString(k("sessions"), JSONArray(list.map { it.toJson() }).toString())?.apply()
    }

    fun delete(id: Long) = save(loadSessions().filter { it.id != id })

    fun clearAll() {
        prefs?.edit()?.remove(k("sessions"))?.remove(k("active"))?.apply()
        _sessions.value = emptyList(); _active.value = null
    }

    // ---------------- addresses ----------------

    private fun lookupAddress(id: Long) {
        scope.launch {
            val s = _sessions.value.firstOrNull { it.id == id } ?: return@launch
            val lat = s.lat ?: return@launch; val lon = s.lon ?: return@launch
            val addr = try { reverseGeocode(lat, lon) } catch (_: Exception) { null } ?: return@launch
            save(loadSessions().map { if (it.id == id) it.copy(address = addr) else it })
        }
    }

    /** OpenStreetMap Nominatim (free). Returns "Street 12, City". */
    suspend fun reverseGeocode(lat: Double, lon: Double): String? = withContext(Dispatchers.IO) {
        val url = "https://nominatim.openstreetmap.org/reverse?format=jsonv2&zoom=18&addressdetails=1&lat=$lat&lon=$lon"
        val j = JSONObject(Http.text(Request.Builder().url(url).header("User-Agent", Http.CONTACT_AGENT).build()))
        val a = j.optJSONObject("address") ?: return@withContext j.optString("display_name").takeIf { it.isNotBlank() }
        val street = listOf(a.optString("road"), a.optString("house_number")).filter { it.isNotBlank() }.joinToString(" ")
        val city = listOf("city", "town", "village", "municipality", "suburb").map { a.optString(it) }.firstOrNull { it.isNotBlank() } ?: ""
        listOf(street, city).filter { it.isNotBlank() }.joinToString(", ").ifBlank { j.optString("display_name") }
    }

    /** Address → coordinates (Nominatim). */
    suspend fun geocode(address: String): Pair<Double, Double>? = withContext(Dispatchers.IO) {
        val url = "https://nominatim.openstreetmap.org/search?format=jsonv2&limit=1&q=" + URLEncoder.encode(address, "UTF-8")
        val a = JSONArray(Http.text(Request.Builder().url(url).header("User-Agent", Http.CONTACT_AGENT).build()))
        if (a.length() == 0) null else a.getJSONObject(0).let { it.getString("lat").toDouble() to it.getString("lon").toDouble() }
    }

    /** Name of a public charger within 120 m, from the chargers LionFlow already loaded for the map. */
    private fun nearbyCharger(lat: Double, lon: Double): String? = try {
        val j = JSONObject(File(cacheDir, "chargers.json").readText())
        val items = j.getJSONArray("items")
        var best: Pair<Double, String>? = null
        for (i in 0 until items.length()) {
            val c = items.getJSONObject(i)
            val d = distanceM(lat, lon, c.optDouble("lat"), c.optDouble("lon"))
            if (d <= 120 && (best == null || d < best.first)) best = d to c.optString("name")
        }
        best?.second?.takeIf { it.isNotBlank() }
    } catch (_: Exception) { null }

    fun distanceM(la1: Double, lo1: Double, la2: Double, lo2: Double): Double {
        val r = 6_371_000.0
        val dLa = Math.toRadians(la2 - la1); val dLo = Math.toRadians(lo2 - lo1)
        val h = sin(dLa / 2).let { it * it } + cos(Math.toRadians(la1)) * cos(Math.toRadians(la2)) * sin(dLo / 2).let { it * it }
        return 2 * r * asin(sqrt(h))
    }
}

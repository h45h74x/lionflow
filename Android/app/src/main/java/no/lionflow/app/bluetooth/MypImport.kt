package no.lionflow.app.bluetooth

import java.time.Instant
import java.time.temporal.ChronoUnit
import org.json.JSONArray
import org.json.JSONObject

data class MypVehicle(
    val vin: String,
    val tripsJson: String,
    val tripCount: Int,
    val statusJson: String?,
    val syncMillis: Long?,
)

/** Converts a MyPeugeot export (.myp) into the server JSON formats the app already parses. */
object MypImport {
    fun parse(text: String): List<MypVehicle> {
        val arr = try { JSONArray(text) } catch (e: Exception) { throw IllegalArgumentException("not a .myp", e) }
        return (0 until arr.length()).map { i ->
            val o = arr.optJSONObject(i)?.takeIf { it.has("vin") } ?: throw IllegalArgumentException("no vin")
            vehicle(o)
        }
    }

    fun firstVin(text: String): String? = runCatching { parse(text).firstOrNull()?.vin?.uppercase() }.getOrNull()

    fun apply(store: BtCarStore, v: MypVehicle): Int {
        val old = store.snapshot(v.vin)
        val merged = LinkedHashMap<String, JSONObject>()
        for (json in listOfNotNull(old?.tripsJson, v.tripsJson)) { // imported last, so it wins
            val a = JSONArray(json)
            for (i in 0 until a.length()) a.getJSONObject(i).let { merged[it.optString("id")] = it }
        }
        val known = old?.tripsJson?.let { j -> JSONArray(j).let { a -> (0 until a.length()).map { a.getJSONObject(it).optString("id") } } }.orEmpty().toSet()
        val oldAt = old?.syncedAtMillis
        val newer = v.syncMillis != null && (oldAt == null || v.syncMillis > oldAt)
        val status = if (newer) v.statusJson else old?.statusJson
        store.saveSnapshot(v.vin, status, JSONArray(merged.values.toList()).toString(), maxOf(oldAt ?: 0, v.syncMillis ?: 0))
        BtSession.imported(v.vin.uppercase(), merged.keys - known) // after saving: only what is really stored counts
        return v.tripCount
    }

    private fun iso(o: JSONObject?): Instant? =
        runCatching { Instant.parse(o?.getString("date")).truncatedTo(ChronoUnit.SECONDS) }.getOrNull()

    private fun vehicle(o: JSONObject): MypVehicle {
        val src = o.optJSONArray("trips") ?: JSONArray()
        val out = JSONArray()
        var newest: JSONObject? = null
        var newestEnd: Instant? = null
        for (i in 0 until src.length()) { // top-level only: MERGED parents already hold their children's totals
            val t = src.optJSONObject(i) ?: continue
            val start = iso(t.optJSONObject("start")) ?: continue
            val end = iso(t.optJSONObject("end")) ?: continue
            val km = t.optDouble("distance", 0.0)
            if (km < 0.1 || t.optDouble("travelTime", 0.0) < 0) continue
            val j = JSONObject()
                .put("id", if (t.has("id")) "myp-" + t.optLong("id") else "myp-p" + t.optLong("idPims"))
                .put("startedAt", start.toString()).put("stoppedAt", end.toString())
                .put("distance", km).put("duration", t.optDouble("travelTime", 0.0))
            val fuel = t.optDouble("fuelConsumption", 0.0)
            if (fuel > 0 && fuel < 2_000_000_000) {
                j.put("energyConsumptions", JSONArray().put(JSONObject().put("type", "Fuel").put("consumption", fuel / 1_000_000)))
            }
            val lvl = t.optDouble("fuelLevel", -1.0)
            if (lvl in 0.0..100.0) j.put("endEnergies", JSONArray().put(JSONObject().put("type", "Fuel").put("level", lvl)))
            out.put(j)
            if (newestEnd == null || end.isAfter(newestEnd)) { newest = t; newestEnd = end }
        }
        return MypVehicle(o.getString("vin"), out.toString(), out.length(), newest?.let { status(it, newestEnd!!) }, newestEnd?.toEpochMilli())
    }

    private fun status(t: JSONObject, end: Instant): String {
        val e = t.getJSONObject("end")
        val s = JSONObject().put("updatedAt", end.toString())
        e.optDouble("mileage", 0.0).takeIf { it > 0 }?.let { s.put("odometer", JSONObject().put("mileage", it)) }
        val lvl = t.optDouble("fuelLevel", -1.0)
        if (lvl in 0.0..100.0) {
            val en = JSONObject().put("type", "Fuel").put("level", lvl)
            if (t.has("fuelAutonomy")) en.put("autonomy", t.optDouble("fuelAutonomy"))
            s.put("energies", JSONArray().put(en))
        }
        val lat = e.optDouble("latitude", 0.0); val lon = e.optDouble("longitude", 0.0)
        if ((lat != 0.0 || lon != 0.0) && e.optInt("quality", 255) != 0) {
            s.put("lastPosition", JSONObject().put("geometry", JSONObject().put("coordinates", JSONArray().put(lon).put(lat))))
        }
        val m = JSONObject()
        t.optDouble("daysUntilNextMaintenance", 4095.0).takeIf { it < 4095 }?.let { m.put("daysBeforeMaintenance", it) }
        // shortcut: the unit of distanceToNextMaintenance is unconfirmed; read as km when 0..50000.
        t.optDouble("distanceToNextMaintenance", -1.0).takeIf { it in 0.0..50_000.0 }?.let { m.put("mileageBeforeMaintenance", it) }
        if (m.length() > 0) s.put("maintenance", m)
        return s.toString()
    }
}

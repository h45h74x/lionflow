package no.lionflow.app.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * Trips the user deleted or corrected by hand, by trip id. Peugeot's server now and then sends a trip with a wrong
 * time (a 2 km drive lasting 264 hours) or two drives merged into one; the server keeps sending it, so the change is
 * kept here and laid over every list of trips, whatever it came from (the server, the history kept on the phone, an
 * import, or the car's own reports). The same rules are in iOS/Core/TripEdits.swift.
 */
class TripEdits(json: String?) {
    /** A trip's corrected values; null keeps the trip's own. */
    data class Edit(val start: Long? = null, val end: Long? = null, val km: Double? = null, val kwh: Double? = null) {
        fun toJson(): JSONObject = JSONObject().apply {
            start?.let { put("start", it) }; end?.let { put("end", it) }
            km?.let { put("km", it) }; kwh?.let { put("kwh", it) }
        }
    }

    val deleted = LinkedHashSet<String>()
    val edits = LinkedHashMap<String, Edit>()

    init {
        val j = try { json?.takeIf { it.isNotBlank() }?.let { JSONObject(it) } } catch (_: Exception) { null }
        j?.optJSONArray("deleted")?.let { a -> for (i in 0 until a.length()) a.optString(i).takeIf { it.isNotEmpty() }?.let { deleted += it } }
        j?.optJSONObject("edits")?.let { o ->
            for (id in o.keys()) {
                val e = o.optJSONObject(id) ?: continue
                fun num(k: String) = if (e.has(k) && !e.isNull(k)) e.optDouble(k).takeIf { !it.isNaN() } else null
                edits[id] = Edit(num("start")?.toLong(), num("end")?.toLong(), num("km"), num("kwh"))
            }
        }
    }

    fun toJson(): String = JSONObject()
        .put("deleted", JSONArray(deleted.toList()))
        .put("edits", JSONObject().apply { edits.forEach { (id, e) -> put(id, e.toJson()) } })
        .toString()

    fun isEmpty() = deleted.isEmpty() && edits.isEmpty()

    /** The list with the deleted trips left out and the corrected ones changed. */
    fun apply(list: List<Trip>): List<Trip> {
        if (isEmpty()) return list
        return list.filter { it.id !in deleted }.map { t -> edits[t.id]?.let { apply(t, it) } ?: t }
    }

    companion object {
        /** One trip with its corrections; duration, average speed and consumption follow from the new values. */
        fun apply(t: Trip, e: Edit): Trip {
            val start = e.start ?: t.startMillis
            val end = e.end ?: t.endMillis
            val km = e.km ?: t.distanceKm
            val kwh = e.kwh ?: t.kwh
            val sec = if (start != null && end != null && end >= start) (end - start) / 1000.0 else t.durationSec
            val timeChanged = e.start != null || e.end != null
            val speed = if ((timeChanged || e.km != null) && sec != null && sec >= 60 && km > 0) km / (sec / 3600) else t.avgSpeedKmh
            val avg = when {
                e.kwh != null -> kwh?.takeIf { it > 0 && km > 0 }?.let { it / km * 100 }
                e.km != null && (kwh ?: 0.0) > 0 && km > 0 -> kwh!! / km * 100
                else -> t.avgKwhPer100
            }
            return t.copy(startMillis = start, endMillis = end, distanceKm = km, durationSec = sec, avgSpeedKmh = speed,
                kwh = kwh, avgKwhPer100 = avg, energyEstimated = if (e.kwh != null) false else t.energyEstimated)
        }
    }
}

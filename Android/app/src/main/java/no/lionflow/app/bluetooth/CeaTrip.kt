package no.lionflow.app.bluetooth

import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import org.json.JSONArray
import org.json.JSONObject

/**
 * A trip that the car sent, converted to the server's JSON formats, which the app can already read: the trip, and
 * the car's status after it.
 * [status] and its time [statusAt] are null when the car's clock can't be right.
 */
class CeaTrip private constructor(val trip: JSONObject, val status: String?, val statusAt: Long?) {
    companion object {
        private const val APPS = "CEA.SmartApps."
        private const val MAINTENANCE = "CEA.VehicleData.Maintenance."

        /** Null when the car's data is not a usable trip. A bad optional field is left out. */
        fun from(t: JSONObject, zone: ZoneId = ZoneId.systemDefault(), now: Instant = Instant.now()): CeaTrip? {
            fun num(key: String) = t.optDouble(key).takeIf { it.isFinite() }
            // The car sends its local time with a "Z". Null also for a time that can never be stored:
            // Instant.parse accepts years that have no place in a time zone or no epoch milliseconds.
            fun time(key: String) = runCatching {
                val raw = Instant.parse(t.optString(key)).truncatedTo(ChronoUnit.SECONDS)
                val zoned = raw.atZone(ZoneOffset.UTC).toLocalDateTime().atZone(zone)
                zoned.toInstant().toEpochMilli() // throws when out of range
                raw to zoned
            }.getOrNull()

            val number = num("${APPS}TripNumber")?.toLong() ?: return null
            val (rawStart, localStart) = time("${APPS}TripStart.Time") ?: return null
            val start = localStart.toInstant()
            val (_, localEnd) = time("${APPS}TripEnd.Time") ?: return null
            // shortcut: a local time in the repeated autumn hour is ambiguous; read as the first one unless the end then precedes the start.
            val end = localEnd.toInstant().let { if (it.isBefore(start)) localEnd.withLaterOffsetAtOverlap().toInstant() else it }
            val from = num("${APPS}TripStart.Mileage") ?: return null
            val odometer = num("${APPS}TripEnd.Mileage") ?: return null
            val km = Math.round((odometer - from) * 10) / 10.0 // the car has one decimal
            if (km < 0.1 || end.isBefore(start)) return null

            val trip = JSONObject()
                .put("id", "cea-$number-${rawStart.epochSecond}")
                .put("startedAt", start.toString()).put("stoppedAt", end.toString())
                .put("distance", km).put("duration", Duration.between(start, end).seconds.toDouble())
            num("${APPS}TripFuelConsumption")?.takeIf { it > 0 && it < 2_000 }?.let {
                trip.put("energyConsumptions", JSONArray().put(JSONObject().put("type", "Fuel").put("consumption", it)))
            }
            val level = num("${MAINTENANCE}FuelLevel")?.takeIf { it in 0.0..100.0 }
            level?.let { trip.put("endEnergies", JSONArray().put(JSONObject().put("type", "Fuel").put("level", it))) }

            val status = JSONObject().put("updatedAt", end.toString())
            if (odometer > 0) status.put("odometer", JSONObject().put("mileage", odometer))
            val range = num("CEA.VehicleData.Engine.FuelAutonomy")?.takeIf { it >= 0 && it < 65535 }
            if (level != null || range != null) {
                val fuel = JSONObject().put("type", "Fuel")
                level?.let { fuel.put("level", it) }
                range?.let { fuel.put("autonomy", it) }
                status.put("energies", JSONArray().put(fuel))
            }
            position(t)?.let { status.put("lastPosition", JSONObject().put("geometry", JSONObject().put("coordinates", it))) }
            // The app has no "overdue" field: overdue shows as due now.
            val overdue = t.optBoolean("${MAINTENANCE}MaintenanceExceed")
            fun due(v: Double) = if (overdue) minOf(v, 0.0) else v
            val m = JSONObject()
            num("${MAINTENANCE}DaysForNextMaintenance")?.takeIf { it > -4095 && it < 4095 }?.let { m.put("daysBeforeMaintenance", due(it)) }
            num("${MAINTENANCE}KMBeforeNextMaintenance")?.takeIf { it in -50_000.0..50_000.0 }?.let { m.put("mileageBeforeMaintenance", due(it)) }
            if (m.length() > 0) status.put("maintenance", m)
            // A status from the future would never be replaced: nothing after it counts as newer.
            val plausible = !end.isAfter(now.plus(1, ChronoUnit.DAYS))
            return CeaTrip(trip, status.toString().takeIf { plausible }, end.toEpochMilli().takeIf { plausible })
        }

        /** [longitude, latitude] from "longitude_position:..,latitude_position:..,..", or null. */
        private fun position(t: JSONObject): JSONArray? {
            if (t.optString("${APPS}TripEnd.GPS.Quality").toIntOrNull(16) == 0) return null
            val parts = t.optString("${APPS}TripEnd.GPS.Current").split(',')
            fun value(key: String) = parts.firstOrNull { it.startsWith("$key:") }?.substringAfter(':')?.toDoubleOrNull()
            val lon = value("longitude_position") ?: return null
            val lat = value("latitude_position") ?: return null
            if (lon !in -180.0..180.0 || lat !in -90.0..90.0 || (lon == 0.0 && lat == 0.0)) return null
            return JSONArray().put(lon).put(lat)
        }
    }
}

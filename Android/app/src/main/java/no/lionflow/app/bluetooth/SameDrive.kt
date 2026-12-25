package no.lionflow.app.bluetooth

import kotlin.math.abs
import no.lionflow.app.model.Trip
import no.lionflow.app.model.TripEdits
import no.lionflow.app.model.TripImport
import org.json.JSONArray
import org.json.JSONObject

/**
 * A drive is stored once, the first time it arrives: in the car's snapshot when the car sends it, or in the imports
 * when a MyPeugeot export does. These are the checks that stop the second copy.
 */
object SameDrive {
    /**
     * Whether a trip from the car and one from an export are the same drive. It is unknown whether the export has the
     * car's false "Z" (local time sent as UTC), so the car's time as it sent it, kept in its id, matches too.
     */
    fun matches(carId: String, carStart: Long?, carKm: Double, importStart: Long?, importKm: Double): Boolean {
        if (abs(carKm - importKm) > 0.2 + 1e-6) return false
        val at = (importStart ?: return false) / 1000
        return starts(carId, carStart).any { abs(it - at) <= 1 }
    }

    /** In seconds. */
    private fun starts(id: String, start: Long?) =
        listOfNotNull(start?.div(1000), if (id.startsWith("cea-")) id.substringAfterLast('-').toLongOrNull() else null)

    /**
     * For a row of an export: whether the Bluetooth car it names already has that trip, by its number ("myp-<number>",
     * as an older version stored it) or as the same drive. Deleted trips count, as do trips of a car with "Trips"
     * switched off. Reads every Bluetooth car's snapshot: build it off the main thread. Null for a row of a car that
     * can't be read: taken as empty, its drives would be stored a second time. That car's rows only.
     */
    fun carsHave(store: BtCarStore): (TripImport.Row) -> Boolean? {
        val cars = store.vins().map { vin ->
            "myp-${vin.takeLast(6)}-" to try {
                store.stored(vin)
                val a = JSONArray(store.storedSnapshot(vin)?.tripsJson ?: "[]")
                val trips = (0 until a.length()).map { Trip.parse(a.getJSONObject(it)) }
                val byStart = HashMap<Long, MutableList<Trip>>() // a lookup, as both sides can hold thousands
                for (t in trips) for (at in starts(t.id, t.startMillis)) byStart.getOrPut(at) { ArrayList() }.add(t)
                trips.mapTo(HashSet()) { it.id } to byStart
            } catch (e: Exception) {
                CeaLog.add("a car's trips can't be read: ${CeaLog.error(e)}")
                null
            }
        }
        return have@{ row ->
            val id = row.json.optString("id")
            val start = row.json.optLong("start")
            var unknown = false
            val found = cars.any { (prefix, car) ->
                if (!id.startsWith(prefix, ignoreCase = true)) return@any false
                if (car == null) { unknown = true; return@any false }
                val (ids, byStart) = car
                "myp-" + id.substring(prefix.length) in ids ||
                    (start / 1000 - 1..start / 1000 + 1).any { s ->
                        byStart[s].orEmpty().any { matches(it.id, it.startMillis, it.distanceKm, start, row.json.optDouble("km")) }
                    }
            }
            if (found) true else if (unknown) null else false
        }
    }

    /** Whether the [imports] of the car [vin] already hold the drive that the car now sends as [trip]. */
    fun imported(imports: String, vin: String, trip: JSONObject): Boolean = runCatching {
        val car = Trip.parse(trip)
        val rows = JSONArray(imports)
        (0 until rows.length()).any { i ->
            val row = rows.getJSONObject(i)
            row.optString("id").startsWith("myp-${vin.takeLast(6)}-", ignoreCase = true) &&
                matches(car.id, car.startMillis, car.distanceKm, row.optLong("start"), row.optDouble("km"))
        }
    }.getOrDefault(false)

    /**
     * The imports and trip edits to store when a backup replaces them. Rows that name one of the Bluetooth cars [vins]
     * stay when the backup lacks them: they can be the only copy of a drive the car has deleted. Their deletions stay
     * with them; all else is the backup's.
     */
    fun keepImports(vins: List<String>, oldImports: String, oldEdits: String, newImports: String, newEdits: String): Pair<String, String> {
        fun rows(json: String) = runCatching { JSONArray(json).let { a -> (0 until a.length()).map { a.getJSONObject(it) } } }.getOrDefault(emptyList())
        val prefixes = vins.map { "myp-${it.takeLast(6)}-" }
        val new = rows(newImports)
        val inNew = new.mapTo(HashSet()) { it.optString("id") }
        val kept = rows(oldImports).filter { row -> row.optString("id").let { id -> id !in inNew && prefixes.any { id.startsWith(it, ignoreCase = true) } } }
        if (kept.isEmpty()) return newImports to newEdits
        val deleted = TripEdits(oldEdits).deleted.intersect(kept.map { it.optString("id") }.toSet())
        val edits = if (deleted.isEmpty()) newEdits else TripEdits(newEdits).also { it.deleted += deleted }.toJson()
        return JSONArray(new + kept).toString() to edits
    }
}

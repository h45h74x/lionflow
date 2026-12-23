package no.lionflow.app.bluetooth

import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BtMergeTest {
    private val vin = "TESTVIN0000000001"
    private val store = BtCarStore(MemoryBtStorage())
    private val raw = Instant.parse("2026-01-02T17:14:42Z").epochSecond

    private fun trip(id: String, start: String, km: Double = 3.3) =
        JSONObject().put("id", id).put("startedAt", start).put("distance", km)
    /** As the car sync writes it: corrected start, raw start in the id. */
    private val cea = trip("cea-7-$raw", "2026-01-02T16:14:42Z")
    private fun ids() = JSONArray(store.snapshot(vin)!!.tripsJson).let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("id") } }
    private fun add(t: JSONObject, status: String? = null, at: Long? = null) = store.merge(vin, listOf(t), status, at)

    @Test fun theSameTripIsNotAddedAgainInEitherOrder() {
        // The import may carry the true UTC time or the car's false Z one.
        for (start in listOf("2026-01-02T16:14:43Z", "2026-01-02T17:14:41Z")) {
            val myp = trip("myp-1", start, 3.5)
            for ((first, second) in listOf(cea to myp, myp to cea)) {
                store.remove(vin)
                assertEquals(setOf(first.getString("id")), add(first))
                assertNull("nothing changed", add(second))
                assertEquals(listOf(first.getString("id")), ids())
            }
        }
    }

    @Test fun otherTripsAreKept() {
        add(cea)
        add(trip("myp-1", "2026-01-02T16:14:44Z")) // 2 s apart
        add(trip("myp-2", "2026-01-02T16:14:42Z", 3.6)) // another distance
        add(trip("myp-3", "2026-01-02T16:14:42Z")); add(trip("cea-8-1", "2026-01-02T16:14:42Z"))
        assertEquals("myp-3 is the same trip as the first; two car trips are never merged", listOf("cea-7-$raw", "myp-1", "myp-2", "cea-8-1"), ids())
    }

    private fun stored() = JSONArray(store.snapshot(vin)!!.tripsJson).getJSONObject(0)

    @Test fun aStoredCarTripIsFinal() {
        add(cea)
        // The same queued trip, read again after the phone's time zone changed.
        assertNull(add(JSONObject(cea.toString()).put("startedAt", "2026-01-02T12:14:42Z")))
        assertEquals("2026-01-02T16:14:42Z", stored().getString("startedAt"))
    }

    @Test fun anImportedTripWithTheSameIdReplaces() {
        val myp = trip("myp-1", "2026-01-02T16:14:42Z")
        add(myp)
        assertNull(add(myp))
        assertEquals(emptySet<String>(), add(JSONObject(myp.toString()).put("distance", 9.0)))
        assertEquals(9.0, stored().getDouble("distance"), 0.0)
    }

    @Test fun onlyANewerStatusReplaces() {
        fun next(n: Int) = trip("cea-$n-$n", "2026-01-0${n}T10:00:00Z")
        add(next(1), "new", 2000)
        add(next(2), "old", 1000); add(next(3), "same", 2000)
        assertEquals("new", store.snapshot(vin)!!.statusJson); assertEquals(2000L, store.snapshot(vin)!!.syncedAtMillis)
        add(next(4), "newer", 3000)
        assertEquals("newer", store.snapshot(vin)!!.statusJson)
        // The car repeats its oldest trip; after a time zone change that one can look newer.
        assertNull(add(next(1), "repeated", 9000))
        assertEquals("newer", store.snapshot(vin)!!.statusJson); assertEquals(3000L, store.snapshot(vin)!!.syncedAtMillis)
    }

    @Test fun nothingForAMissingOrForbiddenCar() {
        assertNull(store.mergeIf(vin, listOf(cea), "s", 1) { true })
        store.add(BtCar(vin, "c", BtEnergy.Petrol, "00:11:22:33:44:55", emptySet(), "cust", "", "peugeot", "NO"))
        assertNull(store.mergeIf(vin, listOf(cea), "s", 1) { false })
        assertNull(store.snapshot(vin))
        assertEquals(setOf("cea-7-$raw"), store.mergeIf(vin, listOf(cea), "s", 1) { true })
    }
}

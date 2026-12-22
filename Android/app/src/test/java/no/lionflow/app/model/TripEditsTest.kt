package no.lionflow.app.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class TripEditsTest {
    private val h = 3_600_000L
    private fun trip(id: String, start: Long, end: Long, km: Double, kwh: Double?) =
        Trip(id, start, end, km, (end - start) / 1000.0, kwh, kwh?.let { it / km * 100 }, 1.0, energyEstimated = true)

    @Test fun deleteAndCorrectSurviveARoundTrip() {
        val e = TripEdits(null)
        e.deleted += "b"
        // A 2 km drive the server says lasted 264 hours: corrected to 20 minutes.
        e.edits["a"] = TripEdits.Edit(end = 1_000_000L + 20 * 60_000L, kwh = 0.5)
        val again = TripEdits(e.toJson())
        val list = listOf(trip("a", 1_000_000L, 1_000_000L + 264 * h, 2.0, null), trip("b", 0, h, 10.0, 2.0), trip("c", 0, h, 30.0, 5.0))
        val out = again.apply(list)
        assertEquals(listOf("a", "c"), out.map { it.id })
        val a = out[0]
        assertEquals(1200.0, a.durationSec!!, 0.001)
        assertEquals(6.0, a.avgSpeedKmh!!, 0.001)
        assertEquals(25.0, a.avgKwhPer100!!, 0.001)
        assertFalse(a.energyEstimated)
        assertEquals(out[1], list[2])
    }

    @Test fun distanceOnlyKeepsTheCarsEnergy() {
        val t = trip("a", 0, h, 10.0, 2.0)
        val out = TripEdits.apply(t, TripEdits.Edit(km = 20.0))
        assertEquals(10.0, out.avgKwhPer100!!, 0.001)
        assertEquals(20.0, out.avgSpeedKmh!!, 0.001)
        val none = TripEdits.apply(trip("b", 0, h, 10.0, null), TripEdits.Edit(kwh = 0.0))
        assertNull(none.avgKwhPer100)
    }

    @Test fun brokenTextIsEmpty() {
        assertEquals(0, TripEdits("not json").edits.size)
        assertEquals(0, TripEdits("").deleted.size)
    }
}

package no.lionflow.app.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RealRangeTest {
    private val now = 1_800_000_000_000L
    private val day = 86_400_000L
    private fun trip(daysAgo: Int, km: Double, kwh: Double?) =
        Trip("t$daysAgo-$km", now - daysAgo * day, now - daysAgo * day + 3_600_000, km, 3600.0, kwh, null, null)

    @Test fun usesTheOwnConsumption() {
        // 100 km at 20 kWh: 20 kWh/100 km; 80 % of 50 kWh = 40 kWh -> 200 km.
        val e = RealRange.estimate(listOf(trip(1, 60.0, 12.0), trip(2, 40.0, 8.0)), 80.0, "Electric", 50.0, now)!!
        assertEquals(20.0, e.kwhPer100, 0.001)
        assertEquals(200.0, e.km, 0.001)
    }

    @Test fun tripsWithoutEnergyAreLeftOut() {
        val e = RealRange.estimate(listOf(trip(1, 100.0, 15.0), trip(1, 300.0, null)), 100.0, "Electric", 45.0, now)!!
        assertEquals(15.0, e.kwhPer100, 0.001)
        assertEquals(300.0, e.km, 0.001)
    }

    @Test fun olderTripsWhenTheLastMonthIsShort() {
        val e = RealRange.estimate(listOf(trip(2, 20.0, 5.0), trip(60, 80.0, 16.0)), 50.0, "Electric", 50.0, now)!!
        assertEquals(21.0, e.kwhPer100, 0.001)
    }

    @Test fun shortTripsAreLeftOut() {
        // 100 km at 18 kWh/100 km, and ten 2 km trips at 40 kWh/100 km: only the longer ones count.
        val short = (1..10).map { trip(1, 2.0 + it * 0.001, 0.8) }
        val e = RealRange.estimate(listOf(trip(1, 60.0, 10.8), trip(2, 40.0, 7.2)) + short, 100.0, "Electric", 50.0, now)!!
        assertEquals(18.0, e.kwhPer100, 0.001)
    }

    @Test fun nothingWithoutEnoughDrivingOrForHybrids() {
        assertNull(RealRange.estimate(listOf(trip(1, 30.0, 6.0)), 80.0, "Electric", 50.0, now))
        assertNull(RealRange.estimate(listOf(trip(1, 100.0, 20.0)), 80.0, "Hybrid", 12.0, now))
        assertNull(RealRange.estimate(listOf(trip(1, 100.0, 20.0)), null, "Electric", 50.0, now))
    }
}

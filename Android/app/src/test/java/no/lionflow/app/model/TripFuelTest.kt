package no.lionflow.app.model

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TripFuelTest {
    private fun raw(km: Double, consumption: Double, avg: Double = consumption / km * 100) = JSONObject(
        """{"id":"t$km-$consumption","distance":$km,"energyConsumptions":[{"type":"Fuel","consumption":$consumption,"avgConsumption":$avg}]}""",
    )

    // Fuel figures in units of 4 ml.
    private val fourMl = listOf(raw(11.3, 140.816), raw(10.8, 256.912), raw(33.3, 623.216), raw(91.8, 980.848),
        raw(2.2, 83.856), raw(1.3, 59.760), raw(0.8, 63.568), raw(0.1, 10.4))

    @Test fun oneScaleForAllTripsOfTheCar() {
        assertEquals(0.004, Trip.fuelScale(fourMl)!!, 0.0)
        val trips = fourMl.map { Trip.parse(it, fuelScale = 0.004) }
        // Guessed trip by trip, these two would be read in different units.
        assertEquals(4.98, trips[0].avgLPer100!!, 0.01)
        assertEquals(15.25, trips[4].avgLPer100!!, 0.01)
        assertEquals(0.563264, trips[0].liters!!, 1e-9)
        // Too short for a distance-based figure: the car's own average, in the same unit.
        assertEquals(41.6, trips[7].avgLPer100!!, 1e-9)
    }

    @Test fun litresAndCentilitresStillRead() {
        val litres = listOf(raw(20.0, 1.2), raw(15.0, 0.9))
        assertEquals(1.0, Trip.fuelScale(litres)!!, 0.0)
        val centilitres = listOf(raw(20.0, 120.0), raw(15.0, 95.0))
        assertEquals(0.01, Trip.fuelScale(centilitres)!!, 0.0)
        assertEquals(6.33, Trip.parse(centilitres[1], fuelScale = 0.01).avgLPer100!!, 0.01)
    }

    @Test fun tooLittleDrivingFallsBackToThePerTripGuess() {
        val few = listOf(raw(12.0, 0.8))
        assertNull(Trip.fuelScale(few))
        assertEquals(0.8, Trip.parse(few[0], fuelScale = null).liters!!, 0.0)
    }
}

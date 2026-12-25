package no.lionflow.app.bluetooth

import org.junit.Assert.*
import org.junit.Test

class BtRemovalTest {
    private fun car(vin: String) = BtCar(vin, "Golf", BtEnergy.Petrol, "AA:BB", setOf(BtFeature.Trips), "c1", "p1", "peugeot", "NO")

    @Test fun removeCallsClearPerVinOnce() {
        val s = BtCarStore(MemoryBtStorage()); s.add(car("V1"))
        val cleared = mutableListOf<String>()
        s.remove("V1") { cleared += "V1" }
        assertEquals(listOf("V1"), cleared); assertNull(s.get("V1"))
    }

    @Test fun removeUnknownVinLeavesTheOtherCars() {
        val s = BtCarStore(MemoryBtStorage()); s.add(car("V1"))
        s.remove("NOPE")
        assertEquals(listOf("V1"), s.all().map { it.vin })
    }
}

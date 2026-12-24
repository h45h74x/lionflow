package no.lionflow.app.bluetooth

import org.junit.Assert.*
import org.junit.Test

class BtRemovalTest {
    private fun car(vin: String) = BtCar(vin, "Golf", BtEnergy.Petrol, "AA:BB", setOf(BtFeature.Trips), "c1", "p1", "peugeot", "NO")

    @Test fun removeCallsClearPerVinOnce() {
        val s = BtCarStore(MemoryBtStorage()); s.add(car("V1"))
        val cleared = mutableListOf<String>()
        BtRemoval.remove(s, "V1", { cleared += it })
        assertEquals(listOf("V1"), cleared); assertNull(s.get("V1"))
    }

    @Test fun removeUnknownVinLeavesTheOtherCars() {
        val s = BtCarStore(MemoryBtStorage()); s.add(car("V1"))
        BtRemoval.remove(s, "NOPE") {}
        assertEquals(listOf("V1"), s.all().map { it.vin })
    }
}

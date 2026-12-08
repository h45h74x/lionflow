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

    @Test fun removeUnknownVinDoesNothing() {
        val s = BtCarStore(MemoryBtStorage()); s.add(car("V1"))
        var called = false
        BtRemoval.remove(s, "NOPE", { called = true })
        assertFalse(called); assertNotNull(s.get("V1"))
    }
}

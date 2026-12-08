package no.lionflow.app.bluetooth

import org.junit.Assert.*
import org.junit.Test

class BtCarStoreTest {
    private fun car(vin: String = "V1", cust: String? = "c1") = BtCar(
        vin, "Golf", BtEnergy.Petrol, "AA:BB", setOf(BtFeature.Trips), cust, "p1", "peugeot", "NO",
    )

    private fun store() = BtCarStore(MemoryBtStorage())

    @Test fun addThenAllReturnsIt() { val s = store(); s.add(car()); assertEquals(listOf(car()), s.all()) }

    @Test fun sameVinReplaces() {
        val s = store(); s.add(car()); s.add(car().copy(name = "New"))
        assertEquals(listOf("New"), s.all().map { it.name })
    }

    @Test fun removeDeletesCarAndSnapshot() {
        val s = store(); s.add(car()); s.saveSnapshot("V1", "{}", null, 5)
        s.remove("V1")
        assertTrue(s.all().isEmpty()); assertNull(s.snapshot("V1")); assertFalse(s.isBluetooth("V1"))
    }

    @Test fun removeLeavesOtherCars() {
        val s = store(); s.add(car("V1")); s.add(car("V2")); s.saveSnapshot("V2", "{}", null, 5)
        s.remove("V1")
        assertEquals(listOf("V2"), s.all().map { it.vin }); assertNotNull(s.snapshot("V2"))
    }

    @Test fun visibleOnlyForMatchingCustomerId() {
        val s = store(); s.add(car("V1", "c1")); s.add(car("V2", "c2"))
        assertEquals(listOf("V1"), s.visibleFor("c1", true).map { it.vin })
        assertEquals(listOf("V2"), s.lockedFor("c1", true).map { it.vin })
    }

    @Test fun lockedWhenSignedOut() {
        val s = store(); s.add(car())
        assertTrue(s.visibleFor("c1", false).isEmpty()); assertEquals(1, s.lockedFor("c1", false).size)
    }

    @Test fun lockedWhenCustomerIdNull() {
        val s = store(); s.add(car(cust = null))
        assertTrue(s.visibleFor(null, true).isEmpty()); assertEquals(1, s.lockedFor(null, true).size)
        assertEquals(1, s.all().size)
    }

    @Test fun reopenedStoreReadsSameCars() {
        val st = MemoryBtStorage(); BtCarStore(st).add(car())
        assertEquals(listOf(car()), BtCarStore(st).all())
    }

    @Test fun snapshotRoundTrip() {
        val s = store(); s.saveSnapshot("V1", "{\"a\":1}", null, 42)
        assertEquals(BtSnapshot("{\"a\":1}", null, 42), s.snapshot("V1"))
    }

    @Test fun setFeaturesPersists() {
        val s = store(); s.add(car()); s.setFeatures("V1", setOf(BtFeature.CarAlerts, BtFeature.ServiceDue))
        assertEquals(setOf(BtFeature.CarAlerts, BtFeature.ServiceDue), s.get("V1")!!.features)
    }
}

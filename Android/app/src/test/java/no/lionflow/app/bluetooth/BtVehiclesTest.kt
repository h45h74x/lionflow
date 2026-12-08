package no.lionflow.app.bluetooth

import no.lionflow.app.api.Vehicle
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull

class BtVehiclesTest {
    private fun online(vin: String) = Vehicle("id-$vin", vin, "thermal", "peugeot", "http://p", "http://m", "208")
    private fun bt(vin: String, energy: BtEnergy = BtEnergy.Electric) = BtCar(
        vin, "My $vin", energy, "AA:BB", emptySet(), null, "p", "opel", "NO",
    )

    @Test fun mergeSameVinShowsOneBluetoothCar() {
        val r = BtVehicles.merge(listOf(online("V1")), listOf(bt("V1")))
        assertEquals(listOf(Vehicle("bt:V1", "V1", "electric", "opel", null, null, "My V1")), r)
    }

    @Test fun mergeAppendsBluetoothOnlyCar() {
        val r = BtVehicles.merge(listOf(online("V1")), listOf(bt("V2", BtEnergy.Hybrid)))
        assertEquals(listOf("id-V1", "bt:V2"), r.map { it.id })
        assertEquals("hybrid", r[1].motorization)
    }

    @Test fun mergeKeepsOnlineCarsUntouched() {
        val s = listOf(online("V1"), online("V2"))
        assertEquals(s, BtVehicles.merge(s, listOf(bt("V3"))).take(2))
    }

    @Test fun excludeDropsBluetoothVins() {
        val r = BtVehicles.excludeBluetooth(listOf(online("V1"), online("V2"))) { it == "V2" }
        assertEquals(listOf("V1"), r.map { it.vin })
    }

    @Test fun pickNullWhenSelectedIsBluetooth() {
        assertNull(BtVehicles.pick(listOf(online("V1")), "V9") { it == "V9" })
    }

    @Test fun pickFallsBackToFirstOtherwise() {
        val l = listOf(online("V1"), online("V2"))
        assertEquals("V2", BtVehicles.pick(l, "V2") { false }?.vin)
        assertEquals("V1", BtVehicles.pick(l, "zz") { false }?.vin)
        assertEquals("V1", BtVehicles.pick(l, null) { false }?.vin)
    }

    @Test fun pickNullListIsNull() {
        assertNull(BtVehicles.pick(emptyList(), "V1") { false })
    }
}

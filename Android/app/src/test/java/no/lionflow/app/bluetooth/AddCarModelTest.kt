package no.lionflow.app.bluetooth

import org.junit.Assert.*
import org.junit.Test

class AddCarModelTest {
    private val ok = AddCarState(Connection.Bluetooth, "VR3UHZKXZMT000001", BtEnergy.Hybrid, "AA:BB")

    @Test fun vinWithIOrQRejected() {
        assertFalse(AddCarModel.vinValid("VR3UHZKXZMT00000I"))
        assertFalse(AddCarModel.vinValid("VR3UHZKXZMT00000Q"))
        assertFalse(AddCarModel.vinValid("VR3UHZKXZMT00000O"))
    }
    @Test fun vinWrongLengthRejected() {
        assertFalse(AddCarModel.vinValid("VR3UHZKXZMT00000"))
        assertFalse(AddCarModel.vinValid("VR3UHZKXZMT0000012"))
    }
    @Test fun lowercaseVinAccepted() = assertTrue(AddCarModel.vinValid("vr3uhzkxzmt000001"))
    @Test fun canSaveWhenComplete() = assertTrue(AddCarModel.canSave(ok, true, "c1"))
    @Test fun cannotSaveWithoutDevice() = assertFalse(AddCarModel.canSave(ok.copy(deviceAddress = null), true, "c1"))
    @Test fun cannotSaveWhenSignedOut() = assertFalse(AddCarModel.canSave(ok, false, "c1"))
    @Test fun cannotSaveWithoutCustomerId() = assertFalse(AddCarModel.canSave(ok, true, null))
    @Test fun onlineConnectionNeverSavesABluetoothCar() =
        assertFalse(AddCarModel.canSave(ok.copy(connection = Connection.Online), true, "c1"))
    @Test fun toCarUpperCasesVin() {
        val car = AddCarModel.toCar(ok.copy(vin = "vr3uhzkxzmt000001"), "c1", "p1", "Peugeot", "NO")
        assertEquals("VR3UHZKXZMT000001", car.vin)
        assertEquals("Peugeot", car.name)
        assertEquals("AA:BB", car.deviceAddress)
        assertEquals("c1", car.customerId)
        assertEquals("Mine", AddCarModel.toCar(ok.copy(name = "Mine"), "c1", "p1", "Peugeot", "NO").name)
    }
    @Test fun defaultFeaturesExcludeCarAlerts() {
        val f = AddCarState().features
        assertFalse(BtFeature.CarAlerts in f)
        assertEquals(4, f.size)
    }
    @Test fun featureOptionsAreAllFiveForEveryEnergy() =
        BtEnergy.values().forEach { assertEquals(5, AddCarModel.featureOptions(it).size) }
}

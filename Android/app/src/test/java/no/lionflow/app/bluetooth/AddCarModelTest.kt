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
    @Test fun aCarThatIsOnlineIsNotAddedOverBluetooth() {
        assertFalse(AddCarModel.canSave(ok, true, "c1") { listOf(ok.vin.lowercase()) })
        assertTrue(AddCarModel.canSave(ok, true, "c1") { listOf("VR3UHZKXZMT000009") })
        assertFalse("the list is not read while the VIN is typed", AddCarModel.onlineCar("VR3") { error("read") })
    }
    private fun file(vararg vins: String) = ImportFile(emptyList(), false, vins.map { MypVehicle(it, emptyList(), false, null, null) })
    private val vin = "VR3UHZKXZMT000001"
    private val other = "VR3UHZKXZMT000002"

    @Test fun cannotSaveWhileTheFileIsReadOrImported() {
        assertFalse(AddCarModel.canSave(ok.copy(reading = true), true, "c1"))
        assertFalse(AddCarModel.canSave(ok.copy(saving = true), true, "c1"))
    }
    @Test fun aPickedFileFillsOnlyAnEmptyVin() {
        assertEquals(other, AddCarModel.picked(ok.copy(vin = ""), file(other.lowercase(), vin)).vin)
        assertEquals(vin, AddCarModel.picked(ok, file(other)).vin)
    }
    @Test fun theVinFollowsTheFileUntilItIsTyped() {
        val first = AddCarModel.picked(ok.copy(vin = ""), file(vin))
        assertEquals(other, AddCarModel.picked(first, file(other)).vin)
        assertEquals("typed", vin, AddCarModel.picked(AddCarModel.typed(first, first.copy(vin = vin + "X")).let { AddCarModel.typed(it, it.copy(vin = vin)) }, file(other)).vin)
        assertEquals("another entry is not typing", other, AddCarModel.picked(AddCarModel.typed(first, first.copy(name = "x")), file(other)).vin)
    }
    @Test fun aFileThatCantBeUsedTakesTheOneBeforeWithIt() {
        val good = AddCarModel.picked(ok.copy(vin = ""), file(vin))
        assertEquals(ok.copy(vin = ""), AddCarModel.unpicked(good.copy(reading = true)))
        assertEquals("a typed VIN stays", vin, AddCarModel.unpicked(AddCarModel.picked(ok, file(other))).vin)
    }
    @Test fun afterAFailedImportTheVinStays() {
        val failed = AddCarModel.picked(ok.copy(vin = ""), file(vin)).copy(failed = true)
        assertTrue(failed.retry)
        assertEquals(vin, AddCarModel.typed(failed, failed.copy(vin = other)).vin)
        assertEquals(vin, AddCarModel.picked(failed, file(other)).vin)
        assertEquals(vin, AddCarModel.unpicked(failed).vin)
        assertFalse(AddCarModel.picked(failed, file(other)).retry)
        assertFalse(AddCarModel.unpicked(failed).retry)
        assertEquals(vin, AddCarModel.typed(failed.copy(failed = false, saving = true), failed.copy(vin = other)).vin)
    }

    @Test fun aFileOfAnotherCarIsToldBeforeSave() {
        assertEquals(other, AddCarModel.otherCar(ok.copy(file = file(other))))
        assertNull(AddCarModel.otherCar(ok.copy(file = file(vin.lowercase()))))
        assertNull(AddCarModel.otherCar(ok.copy(file = file(other, vin))))
        assertNull("not while the VIN is typed", AddCarModel.otherCar(ok.copy(vin = "VR3", file = file(other))))
        assertNull(AddCarModel.otherCar(ok.copy(vin = "", file = file(other))))
        assertNull(AddCarModel.otherCar(ok))
    }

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

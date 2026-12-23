package no.lionflow.app.ui

import android.app.Application
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import no.lionflow.app.api.StellantisApi
import no.lionflow.app.api.Vehicle
import no.lionflow.app.bluetooth.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * What follows a sign-in. The sign-in itself talks to the server through a client tests cannot replace, so its
 * outcome is set on the view model directly.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = SwitchTestApp::class, sdk = [34])
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
class FirstSetupTest {
    private val app get() = RuntimeEnvironment.getApplication() as SwitchTestApp

    @Before fun signedIn() {
        CarSources.store().all().forEach { CarSources.store().remove(it.vin) }
        app.secure.put(StellantisApi.K_REFRESH, "r", "")
        app.secure.put(StellantisApi.K_CUSTOMER, "c1", "")
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** The server said this account has no car for the country. */
    private fun noCar(): AppViewModel {
        app.secure.put("no_cars", "1", "")
        val vm = AppViewModel(app as Application)
        idle()
        @Suppress("UNCHECKED_CAST")
        val state = AppViewModel::class.java.getDeclaredField("_ui").apply { isAccessible = true }.get(vm) as MutableStateFlow<UiState>
        state.value = state.value.copy(phase = Phase.SignedOut, noCar = NoCar("peugeot", "NO"))
        return vm
    }

    @Test fun theBluetoothButtonOpensTheAddCarScreen() {
        val vm = noCar()
        vm.continueWithoutCar(addCar = true); idle()
        assertEquals(Phase.Ready, vm.ui.value.phase)
        assertTrue(vm.ui.value.addCar)
        assertEquals(Connection.Bluetooth, vm.newCarConnection)
        vm.addBluetoothCar(AddCarState(connection = Connection.Bluetooth, vin = "VF3ABCDEFGH123456", deviceAddress = "00:11:22:33:44:55")); idle()
        assertEquals("VF3ABCDEFGH123456", vm.ui.value.vehicle?.vin)
        assertFalse(vm.ui.value.addCar)
        assertEquals(Phase.Ready, vm.ui.value.phase)
    }

    @Test fun bluetoothStaysPreselectedForASecondCar() {
        val vm = noCar()
        vm.addBluetoothCar(AddCarState(connection = Connection.Bluetooth, vin = "VF3ABCDEFGH123456", deviceAddress = "00:11:22:33:44:55")); idle()
        assertEquals(Connection.Bluetooth, vm.newCarConnection)
        app.secure.put("no_cars", null, "")
        assertEquals("the server has cars", Connection.Online, vm.newCarConnection)
    }

    @Test fun continuingWithoutACarOpensTheApp() {
        val vm = noCar()
        vm.continueWithoutCar(); idle()
        assertEquals(Phase.Ready, vm.ui.value.phase)
        assertFalse(vm.ui.value.addCar)
    }

    @Test fun aCarFromTheServerStillGoesToRemoteSetup() {
        val vm = noCar()
        val car = Vehicle("1", "VF3SERVERCAR00000", "Fuel", "Peugeot", null, null)
        AppViewModel::class.java.getDeclaredMethod("finishSignIn", List::class.java, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(vm, listOf(car), false)
        idle()
        assertEquals(Phase.SetupRemote, vm.ui.value.phase)
    }
}

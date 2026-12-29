package no.lionflow.app.ui

import android.app.Application
import android.os.Looper
import androidx.lifecycle.viewModelScope
import java.security.Security
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.cancel
import no.lionflow.app.api.CommandKeepsItsCarTest
import no.lionflow.app.api.Http
import no.lionflow.app.api.RemoteControl
import no.lionflow.app.api.StellantisApi
import no.lionflow.app.api.Vehicle
import no.lionflow.app.data.SettingsStore
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/** "Just locked" and "just pre-heated" are forgotten when another car or account is shown. */
@RunWith(RobolectricTestRunner::class)
@Config(application = AccountTestApp::class, sdk = [34])
@ConscryptMode(ConscryptMode.Mode.OFF)
class SwitchHoldsTest {
    private val app get() = RuntimeEnvironment.getApplication() as AccountTestApp
    private val viewModels = mutableListOf<AppViewModel>()

    private val a = Vehicle("id-a", "VR3TESTCAR000000A", "Electric", "Opel", null, null)
    private val b = Vehicle("id-b", "VR3TESTCAR000000B", "Electric", "Opel", null, null)
    private val c = Vehicle("id-c", "VR3TESTCAR000000C", "Electric", "Opel", null, null)

    private val answers = ConcurrentHashMap<String, String>()

    /** A report from before any command: unlocked, not pre-heating. [km] tells the cars apart. */
    private fun report(km: Int) =
        """{"updatedAt":"2020-01-01T00:00:00Z","odometer":{"mileage":$km},"doorsState":{"lockedStates":["Unlocked"]},"preconditioning":{"airConditioning":{"status":"Disabled"}},"energies":[{"type":"Electric","level":50}],"lastPosition":{"geometry":{"coordinates":[1,2]}}}"""

    @Before fun setUp() {
        Http.testClient = OkHttpClient.Builder().addInterceptor { x ->
            val body = answers.entries.firstOrNull { x.request().url.encodedPath.endsWith(it.key) }?.value
            Response.Builder().request(x.request()).protocol(Protocol.HTTP_1_1).code(if (body == null) 404 else 200).message("x")
                .body((body ?: "{}").toResponseBody(null)).build()
        }.build()
        for ((car, km) in listOf(a to 111, b to 222, c to 333)) answers["/vehicles/${car.id}/status"] = report(km)
        app.settings.saveAccounts(listOf(SettingsStore.Account("", "opel", "NO"), SettingsStore.Account("a2", "opel", "NO")))
        app.settings.activeAccount = ""
        for ((profile, cars) in listOf("a2" to listOf(c), "" to listOf(a, b))) {
            app.secure.profile = profile
            app.secure.put(StellantisApi.K_REFRESH, "r")
            app.secure.put(StellantisApi.K_ACCESS, "t")
            app.secure.put(StellantisApi.K_EXPIRES, (System.currentTimeMillis() + 3_600_000).toString())
            app.secure.put(StellantisApi.K_VEHICLES, JSONArray(cars.map { it.toJson() }).toString())
        }
        // Remote control is set up, with a token that is still good; every command succeeds.
        app.secure.profile = ""
        app.secure.put(StellantisApi.K_CUSTOMER, "cid")
        app.secure.put(RemoteControl.K_OTP, "{}")
        app.secure.put("mqtt_access", "token")
        app.secure.put("mqtt_expires", (System.currentTimeMillis() + 3_600_000).toString())
        val server = CommandKeepsItsCarTest.Server()
        app.remote.newClient = { server }
    }

    @After fun tearDown() {
        // Before the made-up client goes: a late job must not reach the real server.
        viewModels.forEach { it.viewModelScope.cancel() }
        shadowOf(Looper.getMainLooper()).idle()
        Http.testClient = null
        Security.removeProvider("AndroidKeyStore")
    }

    private fun until(what: String, done: () -> Boolean) {
        repeat(500) {
            shadowOf(Looper.getMainLooper()).idle()
            if (done()) return
            Thread.sleep(10)
        }
        throw AssertionError("Timed out waiting for: $what")
    }

    private fun settle() = repeat(30) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }

    private fun AppViewModel.shows(km: Int) = until("car $km") { ui.value.status?.odometerKm == km.toDouble() && !ui.value.refreshing }

    private fun open(): AppViewModel = AppViewModel(app as Application).also { viewModels += it; it.shows(111) }

    /** Reads the car again, so that what is shown is the report with the holds on top. */
    private fun AppViewModel.readAgain() { refresh(); until("read again") { !ui.value.refreshing }; settle() }

    private val AppViewModel.locked get() = ui.value.status?.locked
    private val AppViewModel.heating get() = ui.value.status?.preconditioningOn

    private fun AppViewModel.finish() = until("command answered") { ui.value.commandInProgress == null }.also { settle() }

    private fun AppViewModel.lock() { lockCar(true); finish() }

    private fun AppViewModel.heat() { preconditioning(true); finish() }

    @Test fun aLockedCarStaysShownAsLockedWhileItsReportLags() {
        val vm = open()
        vm.lock()
        vm.readAgain()
        assertEquals(true, vm.locked)
    }

    @Test fun aPreheatingCarStaysShownAsPreheatingWhileItsReportLags() {
        val vm = open()
        vm.heat()
        vm.readAgain()
        assertEquals(true, vm.heating)
    }

    @Test fun theOtherCarIsNotShownAsLocked() {
        val vm = open()
        vm.lock()
        vm.selectVehicle(b)
        vm.shows(222)
        assertEquals(false, vm.locked)
    }

    @Test fun theOtherCarIsNotShownAsPreheating() {
        val vm = open()
        vm.heat()
        vm.selectVehicle(b)
        vm.shows(222)
        assertEquals(false, vm.heating)
    }

    @Test fun theOtherAccountsCarIsNotShownAsLockedOrPreheating() {
        val vm = open()
        vm.lock()
        vm.heat()
        vm.switchTo("a2", c.vin)
        vm.shows(333)
        assertEquals(false, vm.locked)
        assertEquals(false, vm.heating)
    }

    @Test fun reloadingTheCarsKeepsTheLockOfTheCarThatStays() {
        val vm = open()
        vm.lock()
        answers["/user/vehicles"] = """{"_embedded":{"vehicles":[${listOf(a, b).joinToString { """{"id":"${it.id}","vin":"${it.vin}","motorization":"Electric","brand":"Opel"}""" }}]}}"""
        vm.reloadVehicles()
        until("cars reloaded") { !vm.ui.value.reloadingVehicles }
        vm.readAgain()
        assertEquals(111.0, vm.ui.value.status?.odometerKm)
        assertEquals(true, vm.locked)
    }

    @Test fun theNextAccountsCarIsNotShownAsLockedAfterSigningOut() {
        val vm = open()
        vm.lock()
        vm.signOut()
        vm.shows(333)
        assertEquals(false, vm.locked)
    }

    @Test fun aCarThatReloadingTheCarsDropsDoesNotLeaveItsLockBehind() {
        val vm = open()
        vm.lock()
        answers["/user/vehicles"] = """{"_embedded":{"vehicles":[{"id":"id-b","vin":"${b.vin}","motorization":"Electric","brand":"Opel"}]}}"""
        vm.reloadVehicles()
        until("car B") { vm.ui.value.vehicle?.vin == b.vin }
        vm.readAgain()
        assertEquals(222.0, vm.ui.value.status?.odometerKm)
        assertEquals(false, vm.locked)
    }
}

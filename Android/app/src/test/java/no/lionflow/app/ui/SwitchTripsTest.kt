package no.lionflow.app.ui

import android.app.Application
import android.os.Looper
import androidx.lifecycle.viewModelScope
import java.security.Security
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.cancel
import no.lionflow.app.api.Http
import no.lionflow.app.api.StellantisApi
import no.lionflow.app.api.Vehicle
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/** After a switch to another car, nothing the app still reads for the first one reaches the screen. */
@RunWith(RobolectricTestRunner::class)
@Config(application = AccountTestApp::class, sdk = [34])
@ConscryptMode(ConscryptMode.Mode.OFF)
class SwitchTripsTest {
    private val app get() = RuntimeEnvironment.getApplication() as AccountTestApp
    private val viewModels = mutableListOf<AppViewModel>()

    private val a = Vehicle("id-a", "VR3TESTCAR000000A", "Thermal", "Opel", null, null)
    private val b = Vehicle("id-b", "VR3TESTCAR000000B", "Thermal", "Opel", null, null)

    private val answers = ConcurrentHashMap<String, Pair<Int, String>>()
    /** A request for one of these waits until the test lets it go, with the answer set when it was made. */
    private val held = ConcurrentHashMap<String, CountDownLatch>()
    private val asked = CopyOnWriteArrayList<String>()

    @Before fun setUp() {
        Http.testClient = OkHttpClient.Builder().addInterceptor { c ->
            val path = c.request().url.encodedPath
            val hit = answers.entries.firstOrNull { path.endsWith(it.key) }
            val (code, body) = hit?.value ?: (404 to "{}")
            val gate = hit?.let { held[it.key] }
            asked += path
            gate?.await(10, TimeUnit.SECONDS)
            Response.Builder().request(c.request()).protocol(Protocol.HTTP_1_1).code(code).message("x")
                .body(body.toResponseBody(null)).build()
        }.build()
        for ((car, km) in listOf(a to 111, b to 222)) {
            answers["/vehicles/${car.id}/status"] = 200 to
                """{"odometer":{"mileage":$km},"energies":[{"type":"Fuel","level":50}],"lastPosition":{"geometry":{"coordinates":[1,2]}}}"""
            answers["/vehicles/${car.id}/trips"] = 200 to
                """{"_embedded":{"trips":[{"id":"trip-${car.id}","startedAt":"2026-01-01T10:00:00Z","distance":5}]}}"""
        }
        app.secure.profile = ""
        app.secure.put(StellantisApi.K_REFRESH, "r")
        app.secure.put(StellantisApi.K_ACCESS, "t")
        app.secure.put(StellantisApi.K_EXPIRES, (System.currentTimeMillis() + 3_600_000).toString())
        app.secure.put(StellantisApi.K_VEHICLES, JSONArray(listOf(a, b).map { it.toJson() }).toString())
    }

    @After fun tearDown() {
        held.values.forEach { it.countDown() }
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

    /** Time for answers that were let go to reach the screen. */
    private fun settle() = repeat(30) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }

    private fun AppViewModel.trips() = ui.value.trips.map { it.id }

    /** The app open on car A, with its status and trips read. */
    private fun open(): AppViewModel {
        val vm = AppViewModel(app as Application).also { viewModels += it }
        until("car A is shown") { vm.ui.value.status?.odometerKm == 111.0 && vm.trips() == listOf("trip-id-a") && !vm.ui.value.tripsLoading }
        asked.clear()
        return vm
    }

    private fun hold(path: String) = CountDownLatch(1).also { held[path] = it }

    private fun release(path: String) = held.remove(path)!!.countDown()

    @Test fun theOtherCarsTripsLeaveTheScreenAtOnce() {
        val vm = open()
        vm.selectVehicle(b)
        assertEquals(emptyList<String>(), vm.trips())
        until("B's trips") { vm.trips() == listOf("trip-id-b") }
    }

    @Test fun theNewCarDoesNotInheritNoTripsFound() {
        val vm = open()
        answers["/vehicles/id-a/trips"] = 404 to "{}"
        vm.loadTrips()
        until("no trips found for A") { vm.tripsNone }
        vm.selectVehicle(b)
        assertEquals(false, vm.tripsNone)
    }

    @Test fun tripsStillLoadingForTheOtherCarAreNotShown() {
        val vm = open()
        hold("/vehicles/id-a/trips")
        vm.loadTrips()
        vm.selectVehicle(b)
        until("B's trips") { vm.trips() == listOf("trip-id-b") }
        release("/vehicles/id-a/trips")
        settle()
        assertEquals(listOf("trip-id-b"), vm.trips())
        assertEquals(false, vm.ui.value.tripsLoading)
    }

    @Test fun theNewCarIsReadWhileTheOtherCarsRefreshRuns() {
        val vm = open()
        hold("/vehicles/id-a/status")
        vm.refresh()
        vm.selectVehicle(b)
        until("B's status") { vm.ui.value.status?.odometerKm == 222.0 }
        release("/vehicles/id-a/status")
        settle()
        assertEquals(222.0, vm.ui.value.status?.odometerKm)
        assertTrue(asked.any { it.endsWith("/vehicles/id-b/status") })
    }

    @Test fun aFailureForTheOtherCarsTripsSaysNothing() {
        val vm = open()
        answers["/vehicles/id-a/trips"] = 500 to "{}"
        hold("/vehicles/id-a/trips")
        vm.loadTrips()
        vm.selectVehicle(b)
        until("B's trips") { vm.trips() == listOf("trip-id-b") }
        release("/vehicles/id-a/trips")
        settle()
        assertNull(vm.ui.value.message)
        assertEquals(listOf("trip-id-b"), vm.trips())
    }

    @Test fun loadingEndsWhenReloadingTheCarsDropsTheOneBeingRead() {
        val vm = open()
        hold("/vehicles/id-a/trips")
        vm.loadTrips()
        until("loading") { vm.ui.value.tripsLoading }
        answers["/user/vehicles"] = 200 to """{"_embedded":{"vehicles":[{"id":"id-b","vin":"${b.vin}","motorization":"Thermal","brand":"Opel"}]}}"""
        vm.reloadVehicles()
        until("car B") { vm.ui.value.vehicle?.vin == b.vin }
        release("/vehicles/id-a/trips")
        until("loading ends") { !vm.ui.value.tripsLoading }
    }

    /** The other car's refresh ends while the new car's still runs: it must not end that one or report its own error. */
    @Test fun theOtherCarsFailedRefreshLeavesTheNewOneAlone() {
        val vm = open()
        answers["/vehicles/id-a/status"] = 500 to "{}"
        hold("/vehicles/id-a/status")
        val pathB = "/vehicles/id-b/status".also { hold(it) }
        vm.refresh()
        vm.selectVehicle(b)
        release("/vehicles/id-a/status")
        settle()
        assertNull(vm.ui.value.message)
        assertTrue("B is still being read", vm.ui.value.refreshing)
        release(pathB)
        until("B's status") { vm.ui.value.status?.odometerKm == 222.0 }
    }

    /** "No car" for the first car makes the app show its last data: not on the new car's screen. */
    @Test fun theOtherCarsLastStatusIsNotShownForTheNewCar() {
        val vm = open()
        until("A's status is kept") { java.io.File(app.filesDir, "last_status_${a.vin}.json").exists() }
        answers["/vehicles/id-a/status"] = 404 to "{}"
        hold("/vehicles/id-a/status")
        vm.refresh()
        vm.selectVehicle(b)
        until("B's status") { vm.ui.value.status?.odometerKm == 222.0 }
        release("/vehicles/id-a/status")
        settle()
        assertEquals(222.0, vm.ui.value.status?.odometerKm)
        assertEquals(false, vm.ui.value.carUnreachable)
    }
}

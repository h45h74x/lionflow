package no.lionflow.app.ui

import android.app.Application
import android.os.Looper
import java.io.File
import java.time.Instant
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import no.lionflow.app.api.StellantisApi
import no.lionflow.app.api.Vehicle
import no.lionflow.app.bluetooth.*
import no.lionflow.app.model.ChargePower
import no.lionflow.app.model.TripEdits
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The shown trip list of online and Bluetooth cars. The trips requests are answered here, without a network. */
@RunWith(RobolectricTestRunner::class)
@Config(application = SwitchTestApp::class, sdk = [34])
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
class TripListTest {
    @org.junit.After fun realClient() { no.lionflow.app.api.Http.testClient = null }
    private val app get() = RuntimeEnvironment.getApplication() as SwitchTestApp
    private val vinA = "VF3SYNTHETIC000001"
    private val vinB = "VF3SYNTHETIC000002"
    private val vinOnline = "VF3SYNTHETIC000003"
    private var server: List<JSONObject>? = emptyList() // null: the server fails

    @Before fun setUp() {
        CarSources.store().all().forEach { CarSources.store().remove(it.vin) }
        app.secure.put(StellantisApi.K_REFRESH, "r", "")
        app.secure.put(StellantisApi.K_CUSTOMER, "c1", "")
        app.secure.put(StellantisApi.K_ACCESS, "a", "")
        app.secure.put(StellantisApi.K_EXPIRES, (System.currentTimeMillis() + 3_600_000).toString(), "")
        val http = OkHttpClient.Builder().addInterceptor { c ->
            val trips = server ?: throw java.io.IOException("offline")
            val body = JSONObject().put("_embedded", JSONObject().put("trips", JSONArray(trips))).toString()
            Response.Builder().request(c.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        no.lionflow.app.api.Http.testClient = http
        app.api = StellantisApi(app, app.secure, app.settings)
    }

    // Day [d] at [h] o'clock, 30 minutes long.
    private fun at(d: Int, h: Int = 10) = Instant.parse("2026-01-%02dT%02d:00:00Z".format(d, h)).toEpochMilli()
    private fun drive(id: String, d: Int, km: Double = 10.0) = JSONObject().put("id", id)
        .put("startedAt", Instant.ofEpochMilli(at(d)).toString()).put("stoppedAt", Instant.ofEpochMilli(at(d) + 1_800_000).toString())
        .put("distance", km).put("duration", 1800)
    private fun row(id: String, d: Int, km: Double = 10.0) = JSONObject().put("id", id).put("start", at(d))
        .put("end", at(d) + 1_800_000).put("km", km).put("min", 30).put("speed", km * 2)
    private fun imports(vararg rows: JSONObject) { app.settings.importedTripsJson = JSONArray(rows.toList()).toString() }
    private fun carLogged(vin: String, vararg rows: JSONObject) =
        ChargePower.store()!!.edit().putString("ctTrips_$vin", JSONArray(rows.toList()).toString()).apply()

    private fun btCar(vin: String, vararg trips: JSONObject) {
        CarSources.store().add(BtCar(vin, "Car", BtEnergy.Petrol, "00:00:00:00:00:00", BtFeature.values().toSet(), "c1", "", "Peugeot", "NO"))
        CarSources.store().saveSnapshot(vin, null, JSONArray(trips.toList()).toString(), 1)
    }

    private fun btModel(vin: String): AppViewModel {
        app.api.selectedVin = vin
        val vm = AppViewModel(app as Application)
        settle(vm)
        return vm
    }

    /** An online car put on screen directly: opening it the normal way would ask the server for its status. */
    private fun onlineModel(vin: String = vinOnline): AppViewModel {
        app.secure.put(StellantisApi.K_REFRESH, null, "")
        val vm = AppViewModel(app as Application)
        settle(vm)
        app.secure.put(StellantisApi.K_REFRESH, "r", "")
        app.api.selectedVin = vin
        ChargePower.setVin(vin)
        @Suppress("UNCHECKED_CAST")
        val state = AppViewModel::class.java.getDeclaredField("_ui").apply { isAccessible = true }.get(vm) as MutableStateFlow<UiState>
        state.value = state.value.copy(phase = Phase.Ready, vehicle = Vehicle("1", vin, "Fuel", "Peugeot", null, null))
        return vm
    }

    private fun await(job: Job) {
        val end = System.currentTimeMillis() + 10_000
        do { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5) } while (!job.isCompleted && System.currentTimeMillis() < end)
        assertTrue("the import finished", job.isCompleted)
    }

    private fun AppViewModel.import(text: String) = await(importTripsCsv { text })

    private fun AppViewModel.reload(): List<String> { loadTrips(); settle(this); return ui.value.trips.map { it.id } }

    private fun handTag(vm: AppViewModel, id: String) = vm.tags.create("Work", 0).also { vm.tags.set(vm.ui.value.trips.first { t -> t.id == id }, it.id) }

    private fun onlineData() {
        server = listOf(drive("s1", 1), drive("s2", 2, 40.0), drive("s3", 3))
        imports(row("myp--dup", 1), row("myp-999999-x", 4, 70.0), row("csv-y", 5, 80.0))
        carLogged(vinOnline, row("car-new", 6, 90.0), row("car-dup", 1))
        app.settings.tripEditsJson = """{"deleted":["s3"],"edits":{"s2":{"km":41}}}"""
    }

    @Test fun onlineListStaysAsItWas() {
        app.settings.update { it.copy(autoTagTrips = true) }
        onlineData()
        val vm = onlineModel()
        assertEquals(listOf("car-new", "csv-y", "myp-999999-x", "s2", "s1"), vm.reload())
        assertEquals(41.0, vm.ui.value.trips.first { it.id == "s2" }.distanceKm, 0.0)
        handTag(vm, "s1")
        server = server!! + drive("s4", 7)
        vm.reload()
        assertEquals("Work", vm.tags.tagOf("s4")?.name)
    }

    @Test fun offlineListIsTheSavedHistoryWithTheSameSources() {
        onlineData()
        app.settings.update { it.copy(keepTrips = true) }
        val vm = onlineModel()
        val online = vm.reload()
        server = null
        assertEquals(online, vm.reload())
    }

    @Test fun bluetoothListShowsStoredTripsWithEdits() {
        btCar(vinA, drive("cea-3", 3), drive("myp-1001", 2), drive("cea-1", 1))
        app.settings.tripEditsJson = """{"deleted":["cea-1"],"edits":{"cea-3":{"km":12}}}"""
        val vm = btModel(vinA)
        assertEquals(listOf("cea-3", "myp-1001"), vm.reload())
        assertEquals(12.0, vm.ui.value.trips.first().distanceKm, 0.0)
    }

    @Test fun importOnABluetoothCarSurvivesAReload() {
        btCar(vinA, drive("cea-1", 1))
        val vm = btModel(vinA)
        vm.import("""[{"vin":"$vinA","trips":[{"id":7,"startDateTime":${at(2) / 1000},"endDateTime":${at(2) / 1000 + 600},"distance":5}]}]""")
        val shown = vm.ui.value.trips.map { it.id }
        assertEquals(listOf("myp-000001-7", "cea-1"), shown)
        assertEquals(shown, vm.reload())
    }

    @Test fun importKeepsSnapshotTripsOfTheOldFormat() {
        btCar(vinA, drive("myp-1001", 1))
        val vm = btModel(vinA)
        vm.import("""[{"vin":"$vinA","trips":[{"id":7,"startDateTime":${at(2) / 1000},"endDateTime":${at(2) / 1000 + 600},"distance":5}]}]""")
        assertEquals(listOf("myp-000001-7", "myp-1001"), vm.ui.value.trips.map { it.id })
    }

    @Test fun eachCarShowsItsOwnImports() {
        btCar(vinA); btCar(vinB)
        server = emptyList()
        imports(row("myp-000001-a", 1), row("myp-000002-b", 2), row("myp-000009-o", 3), row("csv-c", 4), row("imp-d", 5), row("myp--e", 6))
        val shared = listOf("myp--e", "imp-d", "csv-c")
        val vm = btModel(vinA)
        assertEquals(shared + "myp-000001-a", vm.reload())
        vm.selectVehicle(vm.ui.value.vehicles.first { it.vin == vinB }); settle(vm)
        assertEquals(shared + "myp-000002-b", vm.ui.value.trips.map { it.id })
        assertEquals(shared + "myp-000009-o", onlineModel().reload())
    }

    @Test fun vinCaseDoesNotMatter() {
        val vin = "VF3SYNTHETICABC12X"
        btCar(vin)
        imports(row("myp-abc12x-a", 1))
        assertEquals(listOf("myp-abc12x-a"), btModel(vin).reload())
        server = emptyList()
        assertEquals(emptyList<String>(), onlineModel().reload())
    }

    @Test fun carTripAndImportOfOneDriveShowOnce() {
        btCar(vinA, drive("cea-1", 1))
        imports(row("myp-000001-9", 1))
        assertEquals(listOf("cea-1"), btModel(vinA).reload())
    }

    @Test fun oldSnapshotTripAndItsNewImportShowOnce() {
        btCar(vinA, drive("myp-1001", 1))
        imports(row("myp-000001-1001", 1))
        assertEquals(listOf("myp-1001"), btModel(vinA).reload())
    }

    @Test fun automaticTagsOnABluetoothCar() {
        app.settings.update { it.copy(autoTagTrips = true) }
        btCar(vinA, drive("cea-1", 1))
        val vm = btModel(vinA)
        vm.reload()
        handTag(vm, "cea-1")
        CarSources.store().merge(vinA, listOf(drive("cea-2", 2)), null, 2)
        vm.reload()
        assertEquals("Work", vm.tags.tagOf("cea-2")?.name)
    }

    @Test fun bluetoothCarShowsOnlyItsOwnLoggedTrips() {
        btCar(vinA)
        carLogged(vinA, row("car-own", 1))
        carLogged(vinB, row("car-other", 2))
        ChargePower.store()!!.edit().putString("ctTrips", JSONArray(listOf(row("car-unknown", 3))).toString()).apply()
        ChargePower.setVin("") // as after a restart with a Bluetooth car selected
        assertEquals(listOf("car-own"), btModel(vinA).reload())
        ChargePower.setVin(vinB) // as when the account was switched without the car
        assertEquals(listOf("car-own"), btModel(vinA).reload())
    }

    /** Starts a load, lets the background part finish without delivering it, runs [act], then delivers. */
    private fun duringLoad(vm: AppViewModel, act: () -> Unit) {
        vm.loadTrips(); Thread.sleep(800); act(); settle(vm)
    }

    private val oneImport get() = """[{"vin":"$vinA","trips":[{"id":7,"startDateTime":${at(5) / 1000},"endDateTime":${at(5) / 1000 + 600},"distance":5}]}]"""

    @Test fun deleteDuringABluetoothLoadStaysDeleted() {
        btCar(vinA, drive("cea-1", 1), drive("cea-2", 2))
        val vm = btModel(vinA)
        vm.reload()
        duringLoad(vm) { vm.deleteTrip(vm.ui.value.trips.first { it.id == "cea-2" }) }
        assertEquals(listOf("cea-1"), vm.ui.value.trips.map { it.id })
    }

    @Test fun editDuringABluetoothLoadStays() {
        btCar(vinA, drive("cea-1", 1))
        val vm = btModel(vinA)
        vm.reload()
        duringLoad(vm) { vm.editTrip(vm.ui.value.trips.first(), TripEdits.Edit(km = 99.0)) }
        assertEquals(99.0, vm.ui.value.trips.single().distanceKm, 0.0)
    }

    @Test fun importDuringABluetoothLoadStays() {
        btCar(vinA, drive("cea-1", 1))
        val vm = btModel(vinA)
        vm.reload()
        duringLoad(vm) { vm.import(oneImport) }
        assertEquals(listOf("myp-000001-7", "cea-1"), vm.ui.value.trips.map { it.id })
    }

    @Test fun importDoesNotBringBackADeletedDriveAsACarTrip() {
        server = listOf(drive("s1", 1))
        carLogged(vinOnline, row("car-dup", 1))
        val vm = onlineModel()
        assertEquals(listOf("s1"), vm.reload())
        vm.deleteTrip(vm.ui.value.trips.first())
        vm.import(oneImport.replace(vinA, vinOnline))
        assertEquals(listOf("myp-000003-7"), vm.ui.value.trips.map { it.id })
    }

    /** The server's car list can change the open car without going through selectVehicle. */
    private fun carChangesDuringLoad(vm: AppViewModel) {
        vm.loadTrips()
        val other = Vehicle("2", vinB, "Fuel", "Peugeot", null, null)
        AppViewModel::class.java.getDeclaredMethod("applyVehicleMetadata", List::class.java, Vehicle::class.java)
            .apply { isAccessible = true }.invoke(vm, listOf(other), other)
        settle(vm)
    }

    @Test fun loadingEndsWhenTheCarChangesDuringABluetoothLoad() {
        btCar(vinA, drive("cea-1", 1))
        carChangesDuringLoad(btModel(vinA))
    }

    @Test fun loadingEndsWhenTheCarChangesDuringAnOnlineLoad() {
        server = listOf(drive("s1", 1))
        val vm = onlineModel()
        carChangesDuringLoad(vm)
        server = null
        carChangesDuringLoad(onlineModel())
    }

    @Test fun importStoredBeforeABluetoothLoadDeliversStays() {
        btCar(vinA, drive("cea-1", 1))
        val vm = btModel(vinA)
        vm.reload()
        // Both background parts finish before the main looper runs, so the two arrive in the order started.
        val job = vm.importTripsCsv { oneImport }
        Thread.sleep(800)
        duringLoad(vm) { }
        await(job)
        assertEquals(listOf("myp-000001-7", "cea-1"), vm.ui.value.trips.map { it.id })
    }

    @Test fun switchingCarDuringALoadShowsNothingOfTheOldCar() {
        btCar(vinA, drive("cea-a", 1)); btCar(vinB, drive("cea-b", 2))
        val vm = btModel(vinA)
        vm.reload()
        duringLoad(vm) { vm.selectVehicle(vm.ui.value.vehicles.first { it.vin == vinB }) }
        assertEquals(listOf("cea-b"), vm.ui.value.trips.map { it.id })
        assertEquals(vinB, vm.ui.value.ownTrips?.first)
    }
}

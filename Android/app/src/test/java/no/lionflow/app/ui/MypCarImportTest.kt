package no.lionflow.app.ui

import android.app.Application
import androidx.lifecycle.viewModelScope
import java.io.File
import java.time.Instant
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import no.lionflow.app.api.StellantisApi
import no.lionflow.app.api.Vehicle
import no.lionflow.app.api.toJson
import no.lionflow.app.model.TripEdits
import no.lionflow.app.bluetooth.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A MyPeugeot export imported for a Bluetooth car: the trips go to the imports, the status to the car's snapshot. */
@RunWith(RobolectricTestRunner::class)
@Config(application = SwitchTestApp::class, sdk = [34])
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
class MypCarImportTest {
    private val app get() = RuntimeEnvironment.getApplication() as SwitchTestApp
    private val vin = "VF3SAMPLE00000000"
    private val car = BtCar(vin, "Car", BtEnergy.Petrol, "00:00:00:00:00:00", BtFeature.values().toSet(), "c1", "", "Peugeot", "NO")
    private val sample = File("src/test/resources/myp/sample.myp").readText()
    private val store get() = CarSources.store()
    private lateinit var vm: AppViewModel
    private val zone = java.util.TimeZone.getDefault()
    @org.junit.After fun restoreZone() = java.util.TimeZone.setDefault(zone)

    @Before fun setUp() {
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Europe/Oslo"))
        BtSession.reset()
        store.all().forEach { store.remove(it.vin) }
        app.secure.put(StellantisApi.K_REFRESH, "r", "")
        app.secure.put(StellantisApi.K_CUSTOMER, "c1", "")
        store.add(car)
        app.api.selectedVin = vin
        vm = AppViewModel(app as Application)
        settle(vm)
    }

    /** A fresh car and nothing imported, for a test that runs twice. */
    private fun clear() {
        store.remove(vin); store.add(car); app.api.selectedVin = vin
        app.settings.importedTripsJson = "[]"; app.settings.tripEditsJson = ""
        BtSession.reset()
        vm.loadTrips(); settle(vm)
    }

    /** The car row's "Import MyPeugeot export". */
    private fun start(text: String) = vm.importTripsCsv(vin) { text }
    private fun finish(job: kotlinx.coroutines.Job) {
        val end = System.currentTimeMillis() + 10_000
        while (!job.isCompleted && System.currentTimeMillis() < end) { settle(vm); Thread.sleep(5) }
        assertEquals("the import finished", true, job.isCompleted)
        settle(vm)
    }
    private fun import(text: String = sample) = finish(start(text))
    /** "Import driving data": runs on the main looper, so the test must not block it. */
    private fun importDrivingData(text: String) {
        finish(vm.importTripsCsv { text })
    }
    private fun reload(): List<String> { vm.loadTrips(); settle(vm); return shown() }
    private fun shown() = vm.ui.value.trips.map { it.id }
    private fun ids(json: String) = JSONArray(json).let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("id") } }
    private fun imported() = ids(app.settings.importedTripsJson)
    private fun snapshotIds() = ids(store.snapshot(vin)!!.tripsJson ?: "[]")
    private fun count() = BtSession.state.value.importedCount(vin)

    private fun trip(id: String, start: String, km: Double) = JSONObject().put("id", id).put("startedAt", start)
        .put("stoppedAt", Instant.parse(start).plusSeconds(600).toString()).put("distance", km)
    /** As an older version stored the sample's three trips. */
    private val oldTrips = listOf(
        trip("myp-1001", "2024-03-05T07:30:00Z", 10.0), trip("myp-1002", "2024-03-05T16:00:00Z", 12.5),
        trip("myp-p3", "2024-03-06T08:00:00Z", 17.5),
    )
    /** The sample's first trip as the car sends it: true time, the car's false "Z" time in the id. */
    private val carTrip = trip("cea-5-${Instant.parse("2024-03-05T07:30:00Z").epochSecond}", "2024-03-05T06:30:00Z", 10.0)

    @Test fun tripsGoToTheImportsAndTheStatusToTheSnapshot() {
        val v = MypImport.parse(sample).single()
        import()
        assertEquals(3, imported().size)
        assertEquals("myp-000000-1001", imported().first())
        assertEquals(emptyList<String>(), snapshotIds())
        assertEquals(v.statusJson, store.snapshot(vin)!!.statusJson)
        assertEquals(v.syncMillis, store.snapshot(vin)!!.syncedAtMillis)
        assertEquals("Imported 3 trips", vm.ui.value.message)
        assertEquals(3, count())
        assertEquals(imported().reversed(), shown())
        assertEquals(shown(), reload())
    }

    @Test fun aSecondImportAddsAndCountsNothing() {
        import(); import()
        assertEquals("No new trips. Already there: 3. Left out, car not driven: 0.", vm.ui.value.message)
        assertEquals(3, imported().size)
        assertEquals(3, count())
        BtSession.reset() // next app session, trips already stored
        import()
        assertEquals(0, count())
        assertFalse("a file import is not a connection", BtSession.state.value.isConnected(vin))
    }

    @Test fun anOlderExportKeepsTheNewerStatus() {
        import()
        val status = store.snapshot(vin)!!.statusJson; val at = store.snapshot(vin)!!.syncedAtMillis
        import(sample.replace("2024-", "2020-").replace("\"id\": 10", "\"id\": 20"))
        assertEquals(status, store.snapshot(vin)!!.statusJson)
        assertEquals(at, store.snapshot(vin)!!.syncedAtMillis)
    }

    @Test fun oldSnapshotTripsStayAndAreNotShownTwiceNorBroughtBack() {
        store.merge(vin, oldTrips, null, 1)
        reload()
        vm.deleteTrip(vm.ui.value.trips.first { it.id == "myp-1002" })
        vm.deleteTrip(vm.ui.value.trips.first { it.id == "myp-p3" })
        import()
        assertEquals(listOf("myp-1001"), shown())
        assertEquals(listOf("myp-1001"), reload())
        assertEquals("No new trips. Already there: 3. Left out, car not driven: 0.", vm.ui.value.message)
        assertEquals(0, count())
        assertEquals(listOf("myp-1001", "myp-1002", "myp-p3"), snapshotIds())
    }

    @Test fun anOldSnapshotIdAloneHidesTheImport() {
        // A later export with another distance and time for the same trip number.
        store.merge(vin, listOf(trip("myp-1001", "2023-01-01T10:00:00Z", 3.0)), null, 1)
        import()
        assertEquals(1, shown().count { it.endsWith("1001") })
        assertEquals("Imported trips: 2. Already there: 1. Left out, car not driven: 0.", vm.ui.value.message)
    }

    /** The car sends its local time (Oslo, +1 h then) with a "Z"; [raw] is what it sends. */
    private fun carSends(raw: String, end: String, from: Int, to: Double): Boolean {
        val trip = JSONObject().put("CEA.SmartApps.TripNumber", 5)
            .put("CEA.SmartApps.TripStart.Time", raw).put("CEA.SmartApps.TripEnd.Time", end)
            .put("CEA.SmartApps.TripStart.Mileage", "$from").put("CEA.SmartApps.TripEnd.Mileage", "$to")
        val kept = BtWiring.saveTrip(app.api, store.get(vin)!!, trip)
        settle(vm)
        return kept
    }
    // The sample's first trip, 07:30 to 07:45: with the export's times true, and with the car's false "Z" in the export too.
    private val trueTime = "2024-03-05T08:30:00Z" to "2024-03-05T08:45:00Z"
    private val falseZ = "2024-03-05T07:30:00Z" to "2024-03-05T07:45:00Z"
    private fun sendFirst(t: Pair<String, String>) = carSends(t.first, t.second, 10000, 10010.0)
    private val first = "myp-000000-1001"

    @Test fun aCarTripThenItsImportCountOnce() {
        for (t in listOf(trueTime, falseZ)) {
            clear()
            sendFirst(t)
            val id = snapshotIds().single()
            import()
            assertEquals(3, reload().size)
            assertEquals(id, shown().last())
            assertEquals("Imported trips: 2. Already there: 1. Left out, car not driven: 0.", vm.ui.value.message)
            assertEquals(3, count()) // the car's trip and two new ones
        }
    }

    @Test fun anImportThenItsCarTripIsStoredAndCountedOnce() {
        for (t in listOf(trueTime, falseZ)) {
            clear()
            import()
            assertEquals("acknowledged: the drive is safe", true, sendFirst(t))
            assertEquals(emptyList<String>(), snapshotIds())
            assertEquals(3, reload().size)
            assertEquals(3, count())
        }
    }

    @Test fun aDeletedImportDoesNotComeBackFromTheCar() {
        for (t in listOf(trueTime, falseZ)) {
            clear()
            import()
            vm.deleteTrip(vm.ui.value.trips.first { it.id == first })
            assertEquals(true, sendFirst(t))
            assertEquals(2, reload().size)
            assertEquals(emptyList<String>(), snapshotIds())
            import() // nor from the export again
            assertEquals(2, shown().size)
        }
    }

    @Test fun anEditedOrTaggedImportShowsOnceWhenTheCarSendsIt() {
        for (t in listOf(trueTime, falseZ)) {
            clear()
            import()
            vm.editTrip(vm.ui.value.trips.first { it.id == first }, TripEdits.Edit(km = 11.0))
            vm.tags.set(vm.ui.value.trips.first { it.id == first }, vm.tags.create("Work", 0).id)
            sendFirst(t)
            assertEquals(3, reload().size)
            assertEquals(11.0, vm.ui.value.trips.first { it.id == first }.distanceKm, 0.0)
            assertEquals("Work", vm.tags.tagOf(first)?.name)
        }
    }

    @Test fun aCarTripTheImportHasStillBringsItsNewerStatus() {
        import()
        // The sample's last trip (08:00, 17.5 km), ending later than the export's.
        assertEquals(true, carSends("2024-03-06T08:00:00Z", "2024-03-06T11:00:00Z", 10022, 10039.5))
        assertEquals(emptyList<String>(), snapshotIds())
        assertEquals(Instant.parse("2024-03-06T10:00:00Z").toEpochMilli(), store.snapshot(vin)!!.syncedAtMillis)
        assertEquals(10039.5, JSONObject(store.snapshot(vin)!!.statusJson!!).getJSONObject("odometer").getDouble("mileage"), 0.0)
        assertEquals(3, count())
    }

    @Test fun aDeletedOldTripDoesNotComeBackWithTripsSwitchedOff() {
        for (byDrivingData in listOf(false, true)) {
            clear()
            store.merge(vin, oldTrips, null, 1)
            reload()
            vm.deleteTrip(vm.ui.value.trips.first { it.id == "myp-1002" })
            store.setFeatures(vin, emptySet())
            reload()
            if (byDrivingData) importDrivingData(sample) else import()
            assertEquals(emptyList<String>(), imported())
            assertEquals("No new trips. Already there: 3. Left out, car not driven: 0.", vm.ui.value.message)
        }
    }

    private fun remove() { vm.removeBluetoothCar(vin); settle(vm) }
    private val others = """[{"id":"myp-999999-1","start":1,"end":2,"km":1},{"id":"csv-1","start":1,"end":2,"km":1}]"""

    @Test fun removingTheCarRemovesItsImportsWithEditsAndTags() {
        app.settings.importedTripsJson = others
        import()
        vm.editTrip(vm.ui.value.trips.first { it.id == first }, TripEdits.Edit(km = 11.0))
        vm.tags.set(vm.ui.value.trips.first { it.id == first }, vm.tags.create("Work", 0).id)
        vm.deleteTrip(vm.ui.value.trips.first { it.id == "myp-000000-1002" })
        remove()
        assertEquals(listOf("myp-999999-1", "csv-1"), imported())
        val edits = TripEdits(app.settings.tripEditsJson)
        assertEquals(emptySet<String>(), edits.edits.keys.toSet())
        assertEquals(emptySet<String>(), edits.deleted.toSet())
        assertEquals(emptySet<String>(), vm.tags.data.marks.keys)
    }

    @Test fun importsStayWhenAnOnlineCarHasTheSameLastSix() {
        import()
        val online = Vehicle("1", "VF3ONLINE00000000", "Fuel", "Peugeot", null, null)
        app.secure.put(StellantisApi.K_VEHICLES, JSONArray().put(online.toJson()).toString(), "")
        remove()
        assertEquals(3, imported().size)
        app.secure.put(StellantisApi.K_VEHICLES, null, "")
    }

    @Test fun aFileWithUnreadableTripsDoesNotSayTheExportIsEmpty() {
        import("""[{"vin":"$vin","trips":[{"id":1}]}]""")
        assertEquals("Couldn't read any trips from that file. Send it to me on GitHub and I'll add support for it.", vm.ui.value.message)
        import("""[{"vin":"$vin","trips":[]}]""")
        assertEquals("That file holds no trips: the official app exported an empty list.", vm.ui.value.message)
    }

    @Test fun onlyThisCarsTripsAreStored() {
        val other = JSONArray(sample).getJSONObject(0).put("vin", "VF3OTHER000000001")
        import(JSONArray(sample).put(other).toString())
        assertEquals(3, imported().size)
        assertEquals(true, imported().all { it.startsWith("myp-000000-") })
    }

    @Test fun anotherCarsFileStoresNothing() {
        import(sample.replace(vin, "VF3OTHER000000001"))
        assertEquals(emptyList<String>(), imported())
        assertEquals(null, store.snapshot(vin))
    }

    @Test fun theCarsOwnTripsCountAsAlreadyThereAndTheNumbersAddUp() {
        sendFirst(trueTime)
        val file = JSONArray(sample)
        val trips = file.getJSONObject(0).getJSONArray("trips")
        val still = JSONObject(trips.getJSONObject(1).toString()).put("id", 2000)
        still.getJSONObject("end").put("mileage", still.getJSONObject("start").getDouble("mileage"))
        still.remove("distance")
        // The car's trip twice, two new ones, and one where the car was not driven, twice.
        trips.put(JSONObject(trips.getJSONObject(0).toString())).put(still).put(still)
        import(file.toString())
        assertEquals("Imported trips: 2. Already there: 1. Left out, car not driven: 1.", vm.ui.value.message)
        assertEquals(2, imported().size)
        assertEquals(3, count())
    }

    /** Runs [test] with settings whose writes to disk go through [commit]. */
    private fun withDisk(commit: (() -> Boolean) -> Boolean, test: () -> Unit) {
        val real = app.getSharedPreferences("lf_settings", android.content.Context.MODE_PRIVATE)
        val good = app.settings
        app.settings = no.lionflow.app.data.SettingsStore(object : android.content.SharedPreferences by real {
            override fun edit(): android.content.SharedPreferences.Editor {
                val e = real.edit()
                return object : android.content.SharedPreferences.Editor by e {
                    override fun putString(key: String?, value: String?) = also { e.putString(key, value) }
                    override fun commit() = commit { e.commit() }
                }
            }
        })
        try { vm = AppViewModel(app as Application); settle(vm); test() } finally { app.settings = good }
    }

    @Test fun aBluetoothImportSaysNoSuccessWhenTheDiskWriteFails() = withDisk({ write -> write() && false }) {
        import()
        assertEquals("Couldn't save on this phone", vm.ui.value.message)
        assertEquals("no status before the trips are on disk", null, store.snapshot(vin))
    }

    private val removed = "The car was removed. Nothing was imported."
    private fun assertGone() {
        assertEquals(null, store.get(vin))
        assertEquals(null, store.snapshot(vin))
        assertEquals(emptyList<String>(), imported())
        assertEquals(removed, vm.ui.value.message)
    }

    @Test fun aCarRemovedWhileItsImportRunsStaysRemoved() {
        for (drivingData in listOf(false, true)) {
            clear()
            val job = if (drivingData) vm.importTripsCsv { sample } else start(sample)
            vm.removeBluetoothCar(vin)
            finish(job)
            assertGone()
        }
    }

    /** Runs [action] while the import [start] waits for its trips to reach the disk, then hands over to [check]. */
    private fun duringFlush(start: () -> kotlinx.coroutines.Job, action: () -> Unit, check: () -> Unit) {
        val gate = java.util.concurrent.CountDownLatch(1)
        val flushing = java.util.concurrent.CountDownLatch(1)
        withDisk({ write ->
            if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) { flushing.countDown(); gate.await() }
            write()
        }) {
            val job = start()
            while (flushing.count > 0) { settle(vm); Thread.sleep(5) }
            action()
            gate.countDown()
            finish(job)
            check()
        }
    }

    @Test fun aCarRemovedDuringTheFlushStaysRemoved() = duringFlush({ start(sample) }, { vm.removeBluetoothCar(vin) }) { assertGone() }

    @Test fun aCarRemovedAndAddedAgainDuringItsImportKeepsNothing() = duringFlush({ start(sample) }, { vm.removeBluetoothCar(vin); vm.addBluetoothCar(car) }) {
        assertEquals(emptyList<String>(), imported())
        assertEquals(null, store.snapshot(vin))
        assertEquals(removed, vm.ui.value.message)
    }

    @Test fun theNumbersCountOnlyTheTripsStillThereAfterTheFlush() {
        val other = JSONArray(sample).getJSONObject(0).put("vin", "VF3OTHER000000001")
        val two = JSONArray(sample).put(other).toString()
        duringFlush({ vm.importTripsCsv { two } }, { vm.removeBluetoothCar(vin) }) {
            assertEquals(3, imported().size)
            assertEquals("Imported 3 trips", vm.ui.value.message)
        }
    }

    @Test fun aFileWithTheVinInLowerCaseBringsTheStatusToo() {
        import(sample.replace(vin, vin.lowercase()))
        assertEquals(MypImport.parse(sample).single().statusJson, store.snapshot(vin)?.statusJson)
    }

    @Test fun anEmptyListSaysSoOnTheCarRowToo() {
        import("[]")
        assertEquals("That file holds no trips: the official app exported an empty list.", vm.ui.value.message)
    }

    @Test fun drivesArrivingDuringTheReadAreReadAgainOffTheMainThread() {
        val real = SecureBtStorage(app)
        var watching = false
        var sent = false
        var readOnMain = 0
        lateinit var cars: BtCarStore
        cars = BtCarStore(object : BtStorage by real {
            override fun get(key: String): String? {
                val value = real.get(key)
                if (watching && key.startsWith("snap:")) {
                    if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) { if (app.settings.importedTripsJson == "[]") readOnMain++ }
                    else if (!sent) { sent = true; cars.merge(vin, listOf(carTrip), null, 2) }
                }
                return value
            }
        })
        CarSources.init(cars, { app.api.selectedVin }, { app.api.customerId }, { app.api.isSignedIn }, { app.api.blankStatus(BtVehicles.toVehicle(it)) })
        cars.merge(vin, emptyList(), null, 1)
        watching = true
        import()
        assertEquals(true, sent)
        assertEquals(0, readOnMain)
        assertEquals("the drive that arrived is not stored twice", 2, imported().size)
    }

    @Test fun anImportLeavesTheSelectedCarAndLaterEditsAlone() {
        val second = car.copy(vin = "VF3SECOND00000000")
        store.add(second)
        val job = start(sample)
        vm.addBluetoothCar(second)
        store.setFeatures(vin, emptySet())
        finish(job)
        assertEquals(second.vin, vm.ui.value.vehicle?.vin)
        assertEquals(emptySet<BtFeature>(), store.get(vin)!!.features)
        assertEquals(3, imported().size)
    }

    @Test fun anExportWithAByteOrderMarkOrInUtf16Works() {
        for (bytes in listOf(("\uFEFF" + sample).toByteArray(), sample.toByteArray(Charsets.UTF_16))) {
            clear()
            import(no.lionflow.app.model.TripImport.decode(bytes))
            assertEquals(3, imported().size)
        }
    }

    /** The car hands a drive over at any point of a running import: it is stored once. */
    @Test fun aDriveTheCarSendsWhileItsImportRunsIsStoredOnce() {
        for (steps in 0..5) {
            clear()
            val job = start(sample)
            repeat(steps) { Thread.sleep(200); org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).runOneTask() }
            Thread.sleep(200)
            val trip = JSONObject().put("CEA.SmartApps.TripNumber", 5)
                .put("CEA.SmartApps.TripStart.Time", trueTime.first).put("CEA.SmartApps.TripEnd.Time", trueTime.second)
                .put("CEA.SmartApps.TripStart.Mileage", "10000").put("CEA.SmartApps.TripEnd.Mileage", "10010.0")
            BtWiring.saveTrip(app.api, store.get(vin)!!, trip)
            finish(job)
            assertEquals("after $steps steps: ${snapshotIds()} ${imported()}", 3, snapshotIds().size + imported().size)
        }
    }

    @Test fun importsShowWithTripsSwitchedOff() {
        store.setFeatures(vin, emptySet())
        import()
        assertEquals(3, reload().size)
    }
}

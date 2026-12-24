package no.lionflow.app.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.runBlocking
import no.lionflow.app.api.StellantisApi
import no.lionflow.app.bluetooth.*
import no.lionflow.app.data.SecureStore
import no.lionflow.app.model.TripImport
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A full disk for the files in [failing]: like Android, commit() changes the memory copy and returns false. */
private class Disk(base: Context) : ContextWrapper(base) {
    val failing = HashSet<String>()
    /** Only this commit from now fails (1 = the next one); 0 = none. */
    var failAt = 0
    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
        val real = super.getSharedPreferences(name, mode)
        return object : SharedPreferences by real {
            override fun edit(): SharedPreferences.Editor {
                val e = real.edit()
                return object : SharedPreferences.Editor by e {
                    override fun commit() = e.commit() && --failAt != 0 && name !in failing
                }
            }
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(application = SwitchTestApp::class, sdk = [34])
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
class BtStorageFailureTest {
    private val app get() = RuntimeEnvironment.getApplication() as SwitchTestApp
    private lateinit var disk: Disk
    private lateinit var store: BtCarStore
    private val vin = "TESTVIN0000000001"
    private val car = BtCar(vin, "c", BtEnergy.Petrol, "00:11:22:33:44:55", BtFeature.values().toSet(), "cust-2", "2", "opel", "DE")
    private val prefs get() = app.getSharedPreferences(SecureBtStorage.FILE, 0)

    @Before fun setUp() {
        BtSession.reset()
        app.secure.profile = ""
        app.secure.put(StellantisApi.K_REFRESH, "r", "2")
        app.secure.put(StellantisApi.K_CUSTOMER, "cust-2", "2")
        disk = Disk(app)
        store = BtCarStore(SecureBtStorage(disk))
        CarSources.init(store, { app.api.selectedVin }, { "cust-2" }, { true }, { app.api.blankStatus(BtVehicles.toVehicle(it)) })
        store.add(car)
    }

    private fun trip(n: Int) = listOf(JSONObject().put("id", "cea-$n").put("distance", n.toDouble()))
    private fun trips() = JSONArray(store.snapshot(vin)!!.tripsJson).length()

    /** Makes [key] undecryptable; the returned function makes it readable again. */
    private fun garble(key: String): () -> Unit {
        val good = prefs.getString(key, null)!!
        prefs.edit().putString(key, "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA").commit()
        return { prefs.edit().putString(key, good).commit() }
    }

    private fun assertUnwritten(block: () -> Unit) {
        val before = HashMap(prefs.all)
        assertThrows(Exception::class.java) { block() }
        assertEquals(before, prefs.all)
    }

    @Test fun anUnreadableHistoryIsNotOverwritten() {
        store.merge(vin, trip(1), null, 1)
        val restore = garble("snap:$vin")
        assertNull(store.snapshot(vin))
        assertUnwritten { store.merge(vin, trip(2), null, 2) }
        restore()
        store.merge(vin, trip(2), null, 2)
        assertEquals(2, trips())
    }

    @Test fun anUnreadableCarRecordKeepsTheTripInTheCar() {
        val restore = garble("car:$vin")
        assertUnwritten { store.mergeIf(vin, trip(1), null, 1) { true } }
        assertUnwritten { store.setFeatures(vin, emptySet()) }
        restore()
        assertNotNull(store.mergeIf(vin, trip(1), null, 1) { true })
    }

    @Test fun anUnreadableIndexDoesNotDropTheOtherCars() {
        val restore = garble("_keys")
        assertTrue(store.all().isEmpty())
        assertUnwritten { store.add(car.copy(vin = "TESTVIN0000000002")) }
        restore()
        store.add(car.copy(vin = "TESTVIN0000000002"))
        assertEquals(2, store.all().size)
    }

    @Test fun displayReadsOfUnreadableDataNeitherThrowNorWrite() {
        store.saveToken(vin, "{}"); store.merge(vin, trip(1), "{}", 1)
        prefs.all.keys.forEach { garble(it) }
        val before = HashMap(prefs.all)
        assertTrue(store.all().isEmpty())
        assertNull(store.get(vin)); assertNull(store.snapshot(vin)); assertNull(store.token(vin)); assertNull(store.seenAt(vin))
        store.markSeen(vin, 5)
        store.forgetTokens("2", "cust-2")
        assertNull(CarSources.forVin(vin))
        BtSession.connected(vin)
        assertEquals(before, prefs.all)
    }

    @Test fun aCorruptSnapshotStaysAsItIs() {
        for (bad in listOf("{broken", """{"trips":"[{","at":1}""", """{"trips":"[]","at":"x"}""")) {
            val memory = MemoryBtStorage()
            val s = BtCarStore(memory)
            memory.put("snap:$vin", bad)
            assertThrows(bad, Exception::class.java) { s.merge(vin, trip(1), null, 2) }
            assertEquals(bad, memory.get("snap:$vin"))
        }
    }

    @Test fun aFailedWriteThrowsAndLeavesTheOldValue() {
        store.merge(vin, trip(1), null, 1)
        disk.failing += SecureBtStorage.FILE
        assertThrows(Exception::class.java) { store.merge(vin, trip(2), null, 2) }
        assertEquals(1, trips())
        assertThrows(Exception::class.java) { store.remove(vin) }
        assertEquals(listOf(vin), store.all().map { it.vin })
        store.markSeen(vin, 5) // best effort
    }

    @Test fun theSignInStoreBehavesAsBefore() {
        val main = SecureStore(disk)
        disk.failing += "lf_secure"
        main.put(StellantisApi.K_REFRESH, "rotated", now = true)
        assertEquals("rotated", main.get(StellantisApi.K_REFRESH))
    }

    private fun fill() {
        store.add(car); store.saveToken(vin, "{}"); store.merge(vin, trip(1), "{}", 1); store.markSeen(vin, 5)
    }

    /** Nothing is stored but the key index, and that is empty. */
    private fun assertAllDeleted(message: String) {
        assertEquals(message, setOf("_keys"), prefs.all.keys)
        assertTrue(message, SecureBtStorage(disk).keys().isEmpty())
    }

    @Test fun aRemovalThatFailsPartWayCanBeRepeated() {
        var n = 0
        do {
            fill()
            disk.failAt = ++n
            val failed = runCatching { BtRemoval.remove(store, vin) {} }.isFailure
            val reached = disk.failAt <= 0
            disk.failAt = 0
            // Told it failed: the car is still there. Otherwise only the key index could be behind.
            assertEquals("commit $n", if (failed) listOf(vin) else emptyList<String>(), store.all().map { it.vin })
            assertEquals("commit $n", failed, store.get(vin) != null)
            BtRemoval.remove(store, vin) {}
            assertAllDeleted("commit $n")
        } while (reached)
        assertTrue("every commit of remove() was tried", n > 8)
    }

    /** An import holds the drive that the car sends: [FakeCar.trip], by the car's own time. */
    private val heldByImport = """[{"id":"myp-000001-1","start":${java.time.Instant.parse("2026-01-02T17:14:42Z").toEpochMilli()},"km":3.3}]"""

    @Test fun theCarKeepsItsTripWhileTheImportThatHoldsItIsNotOnDisk() {
        app.settings = no.lionflow.app.data.SettingsStore(disk)
        BtWiring.init(app)
        CarSources.init(store, { app.api.selectedVin }, { "cust-2" }, { true }, { app.api.blankStatus(BtVehicles.toVehicle(it)) })
        app.settings.importedTripsJson = heldByImport
        disk.failing += "lf_settings"
        assertFalse(BtWiring.saveTrip(app.api, car, FakeCar.trip(1)))
        disk.failing.clear()
        assertTrue(BtWiring.saveTrip(app.api, car, FakeCar.trip(1)))
        assertEquals("not stored a second time", 0, JSONArray(store.snapshot(vin)!!.tripsJson ?: "[]").length())
    }

    /** With Android's own preferences: an empty commit writes a change whose earlier write failed, or says it can't. */
    @Test fun flushWritesWhatAnEarlierWriteCouldNot() {
        app.settings.importedTripsJson = "[1]"
        assertTrue(app.settings.flush())
        val dir = java.io.File(app.applicationInfo.dataDir, "shared_prefs")
        val away = java.io.File(dir.path + ".away")
        assertTrue(dir.renameTo(away))
        dir.writeText("a file where the directory belongs: nothing can be written")
        app.settings.importedTripsJson = "[2]"
        assertFalse(app.settings.flush())
        assertFalse("and again", app.settings.flush())
        assertTrue(dir.delete() && away.renameTo(dir))
        assertTrue(app.settings.flush())
        assertTrue("[2]" in java.io.File(dir, "lf_settings.xml").readText())
    }

    private val shared = """[{"id":"myp-000001-3","start":1,"end":2,"km":1}]"""

    @Test fun anUnreadableOtherCarKeepsTheImportsItMayShare() {
        app.secure.profile = "2"
        store.add(car.copy(vin = "TESTVIN9000000001"))
        val vm = AppViewModel(app)
        app.settings.importedTripsJson = shared
        garble("car:TESTVIN9000000001")
        vm.removeBluetoothCar(vin)
        assertNull(store.get(vin))
        assertEquals(shared, app.settings.importedTripsJson)
    }

    @Test fun aRemovedCarLeavesTheScreenEvenWhenItsImportsCannotBeJudged() {
        app.secure.profile = "2"
        val vm = AppViewModel(app)
        app.settings.importedTripsJson = "[{broken"
        vm.removeBluetoothCar(vin)
        assertNull(store.get(vin))
        assertEquals(emptyList<String>(), vm.ui.value.vehicles.map { it.vin })
        assertNull(vm.ui.value.message)
        assertEquals("[{broken", app.settings.importedTripsJson)
    }

    @Test fun aRemovalThatFailsKeepsTheCarsImports() {
        app.secure.profile = "2"
        val vm = AppViewModel(app)
        val imports = """[{"id":"myp-000001-3","start":1,"end":2,"km":1}]"""
        app.settings.importedTripsJson = imports
        disk.failing += SecureBtStorage.FILE
        vm.removeBluetoothCar(vin)
        assertEquals(imports, app.settings.importedTripsJson)
    }

    @Test fun removingACarWithAnUnreadableRecordDeletesEverything() {
        fill()
        garble("car:$vin")
        BtRemoval.remove(store, vin) {}
        assertAllDeleted("unreadable record")
    }

    /** One connection of a car that holds one trip. */
    private fun drive(): FakeCar = runBlocking {
        val fake = FakeCar(stored = listOf(FakeCar.trip(1)))
        val backup = TripBackup(SecureBtStorage(disk, TripBackup.FILE))
        CeaServer.serve(FakeListener(fake), car, "test.app", onTrip = { BtWiring.saveTrip(app.api, car, it) }, backup = { backup.save(vin, it) }) { _, _ ->
            JSONObject().put("token", "T").put("token_signature", "S")
        }
        fake
    }

    @Test fun aTripThatCannotBeStoredIsNotAcknowledged() {
        disk.failing += SecureBtStorage.FILE
        assertTrue(drive().acked.isEmpty())
        assertTrue("nor when the car offers it again", drive().acked.isEmpty())
        disk.failing.clear()
        assertEquals(listOf<Any?>(1), drive().acked.toList())
        assertEquals(1, trips())
    }

    @Test fun aTripThatCannotBeBackedUpIsNotAcknowledged() {
        disk.failing += TripBackup.FILE
        assertTrue(drive().acked.isEmpty())
        assertNull(store.snapshot(vin))
    }

    private fun export() = listOf(MypVehicle(vin, TripImport.parse("""[{"vin":"$vin","trips":[{"id":3,"startDateTime":100,"endDateTime":700,"distance":3}]}]"""), false, "{}", 3))

    @Test fun tripsStayWhenTheStatusCannotBeSaved() = runBlocking {
        app.secure.profile = "2"
        val vm = AppViewModel(app)
        disk.failing += SecureBtStorage.FILE
        importInto(app, car, export(), vm)
        assertEquals("Couldn't save on this phone", vm.ui.value.message)
        assertEquals("myp-000001-3", JSONArray(app.settings.importedTripsJson).getJSONObject(0).getString("id"))
    }

    @Test fun theScreensSurviveAStoreThatCannotWrite() = runBlocking {
        app.secure.profile = "2"
        val vm = AppViewModel(app)
        disk.failing += SecureBtStorage.FILE
        assertFalse(vm.addBluetoothCar(car.copy(vin = "TESTVIN0000000002")))
        assertNotNull(vm.ui.value.message)
        vm.clearMessage()
        vm.removeBluetoothCar(vin)
        assertNotNull(vm.ui.value.message)
        importInto(app, car, export(), vm)
        app.api.signOut()
        assertEquals(listOf(vin), store.all().map { it.vin })
    }

    @Test fun theScreensSurviveAnUnreadableStore() = runBlocking {
        app.secure.profile = "2"
        val vm = AppViewModel(app)
        store.merge(vin, trip(1), null, 1)
        prefs.all.keys.forEach { garble(it) }
        val before = HashMap(prefs.all)
        vm.addBluetoothCar(car)
        vm.removeBluetoothCar(vin)
        importInto(app, car, export(), vm)
        app.api.signOut()
        assertEquals("nothing is written", before, prefs.all)
    }
}

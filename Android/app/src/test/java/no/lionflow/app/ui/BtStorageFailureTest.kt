package no.lionflow.app.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.runBlocking
import no.lionflow.app.api.StellantisApi
import no.lionflow.app.bluetooth.*
import no.lionflow.app.data.SecureStore
import no.lionflow.app.model.TripImport
import okhttp3.ResponseBody.Companion.toResponseBody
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

    @Test fun theBluetoothStorageKeepsLargeValuesOutOfTheKeyStore() {
        store.merge(vin, trip(1), null, 1)
        assertTrue(prefs.all.isNotEmpty() && prefs.all.values.all { it.toString().startsWith("v1:") })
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

    /** Older versions listed the keys in one stored value: damaged, it hid every car. The entries name themselves. */
    @Test fun aDamagedKeyListHidesNoCar() {
        prefs.edit().putString("_keys", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA").commit()
        assertEquals(listOf(vin), store.all().map { it.vin })
        store.add(car.copy(vin = "TESTVIN0000000002"))
        assertEquals(2, store.all().size)
    }

    private val other = "TESTVIN0000000002"
    private fun twoCarsExport() = TripImport.parse("""[{"vin":"$vin","trips":[{"id":3,"startDateTime":100,"endDateTime":700,"distance":3}]},
        {"vin":"$other","trips":[{"id":4,"startDateTime":9000,"endDateTime":9700,"distance":4}]}]""")

    @Test fun anUnreadableCarBlocksOnlyItsOwnTrips() = runBlocking {
        app.secure.profile = "2"
        store.add(car.copy(vin = other)); store.merge(other, trip(1), null, 1)
        val vm = AppViewModel(app)
        val heal = garble("snap:$other")
        vm.applyImport(ImportFile(twoCarsExport(), false, emptyList()))
        assertEquals("Imported trips: 1. Not imported, because that car's data can't be read: 1. Try again later.", vm.ui.value.message)
        assertTrue("myp-000001-3" in app.settings.importedTripsJson)
        assertFalse("myp-000002-4" in app.settings.importedTripsJson)
        heal()
        vm.applyImport(ImportFile(twoCarsExport(), false, emptyList()))
        assertTrue("myp-000002-4" in app.settings.importedTripsJson)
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
        main.put(StellantisApi.K_REFRESH, "rotated", vital = true)
        assertEquals("rotated", main.get(StellantisApi.K_REFRESH))
    }

    private fun fill() {
        store.add(car); store.saveToken(vin, "{}"); store.merge(vin, trip(1), "{}", 1); store.markSeen(vin, 5)
    }

    /** Nothing is stored but the key index, and that is empty. */
    private fun assertAllDeleted(message: String) {
        assertEquals(message, emptySet<String>(), prefs.all.keys)
        assertTrue(message, SecureBtStorage(disk).keys().isEmpty())
    }

    @Test fun aRemovalThatFailsPartWayCanBeRepeated() {
        var n = 0
        do {
            fill()
            disk.failAt = ++n
            val failed = runCatching { store.remove(vin) }.isFailure
            val reached = disk.failAt <= 0
            disk.failAt = 0
            // Told it failed: the car is still there. Otherwise only the key index could be behind.
            assertEquals("commit $n", if (failed) listOf(vin) else emptyList<String>(), store.all().map { it.vin })
            assertEquals("commit $n", failed, store.get(vin) != null)
            store.remove(vin)
            assertAllDeleted("commit $n")
        } while (reached)
        assertTrue("every commit of remove() was tried", n > 3)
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
        store.remove(vin)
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

    private fun export() = TripImport.parse("""[{"vin":"$vin","trips":[{"id":3,"startDateTime":100,"endDateTime":700,"distance":3}]}]""")
        .let { ImportFile(it, false, listOf(MypVehicle(vin, it, false, "{}", 3))) }

    @Test fun tripsStayWhenTheStatusCannotBeSaved() = runBlocking {
        app.secure.profile = "2"
        val vm = AppViewModel(app)
        disk.failing += SecureBtStorage.FILE
        vm.applyImport(export(), vin)
        assertEquals("Couldn't save on this phone", vm.ui.value.message)
        assertEquals("myp-000001-3", JSONArray(app.settings.importedTripsJson).getJSONObject(0).getString("id"))
    }

    @Test fun anImportStopsOnAnUnreadableCarOrHistory() = runBlocking {
        app.secure.profile = "2"
        val vm = AppViewModel(app)
        store.merge(vin, trip(1), null, 1)
        for (key in listOf("snap:$vin", "car:$vin")) for (row in listOf(vin, null)) {
            val heal = garble(key)
            vm.clearMessage()
            vm.applyImport(export(), row)
            assertEquals(key, "Imported trips: 0. Not imported, because that car's data can't be read: 1. Try again later.", vm.ui.value.message)
            assertEquals(key, "[]", app.settings.importedTripsJson)
            heal()
        }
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
        vm.applyImport(export(), vin)
        app.api.signOut()
        assertEquals(listOf(vin), store.all().map { it.vin })
    }

    @Test fun theScreensSurviveAnUnreadableStore() = runBlocking {
        app.secure.profile = "2"
        val vm = AppViewModel(app)
        store.merge(vin, trip(1), null, 1)
        prefs.all.keys.forEach { garble(it) }
        val before = HashMap(prefs.all)
        vm.applyImport(export(), vin)
        app.api.signOut()
        lookupFails = { true }
        try { assertFalse(vm.addBluetoothCar(car)) } finally { lookupFails = { false } }
        assertEquals("nothing is written", before, prefs.all)
        assertEquals("nothing is stored blindly", "[]", app.settings.importedTripsJson)
    }

    private fun copies(n: Int) = TripBackup(SecureBtStorage(disk, TripBackup.FILE)) { 0L }.also { b ->
        repeat(n) { b.save(vin, JSONObject().put("CEA.SmartApps.TripNumber", it)) }
    }
    private fun copyKeys() = SecureBtStorage(disk, TripBackup.FILE).keys()

    @Test fun theRawCopiesGoInOneWrite() {
        val backup = copies(5)
        backup.save("TESTVIN0000000002", JSONObject())
        disk.failAt = 2
        backup.delete(vin)
        assertEquals("one write", 1, disk.failAt)
        disk.failAt = 0
        assertEquals(setOf("trip|TESTVIN0000000002|unknown|0"), copyKeys())
    }

    @Test fun rawCopiesThatCannotBeDeletedAllStay() {
        val backup = copies(3)
        disk.failing += TripBackup.FILE
        assertThrows(Exception::class.java) { backup.delete(vin) }
        assertEquals(3, copyKeys().size)
    }

    /** After a new key nothing of the old Bluetooth data can be read: it goes, and Bluetooth works as with no car. */
    private fun keyReplaced(loseKey: (onRequest: () -> Unit) -> Unit) {
        store.saveToken(vin, "{}"); store.merge(vin, trip(1), "{}", 1)
        TripBackup(SecureBtStorage(app, TripBackup.FILE)).save(vin, FakeCar.trip(1))
        loseKey {}
        assertEquals("new", app.secure.get(StellantisApi.K_REFRESH, "2"))
        assertTrue(store.all().isEmpty())
        assertNull(CarSources.forVin(vin))
        assertFalse(BtWiring.saveTrip(app.api, car, FakeCar.trip(1)))
        assertEquals(emptyList<String>(), AppViewModel(app).ui.value.vehicles.map { it.vin })
        store.add(car)
        TripBackup(SecureBtStorage(app, TripBackup.FILE)).save(vin, FakeCar.trip(1))
        assertEquals(listOf(vin), store.all().map { it.vin })
    }

    private fun server(onRequest: () -> Unit) {
        no.lionflow.app.api.Http.testClient = okhttp3.OkHttpClient.Builder().addInterceptor { c ->
            onRequest()
            okhttp3.Response.Builder().request(c.request()).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("x")
                .body("""{"access_token":"a","refresh_token":"new","expires_in":3600}""".toResponseBody(null)).build()
        }.build()
    }

    @Test fun keyReplacedAtSignInLeavesBluetoothUsable() = keyReplaced {
        keys["lionflow_master_key"] = javax.crypto.spec.SecretKeySpec(ByteArray(3), "AES")
        server {}
        app.secure.profile = "2"
        runBlocking { app.api.exchangeCode("code") }
    }

    @Test fun keyReplacedDuringARenewalLeavesBluetoothUsable() = keyReplaced {
        server { keys.clear() }
        runBlocking { app.api.renewProfile("2", "opel", "DE") }
    }

    private fun listed(vm: AppViewModel) = vm.ui.value.vehicles.map { it.vin }
    private fun screenWithTheCar(): AppViewModel {
        server {}
        app.secure.profile = "2"
        app.api.selectedVin = vin
        return AppViewModel(app).also { assertEquals(listOf(vin), listed(it)) }
    }

    @Test fun aCarTheStoreNoLongerHasLeavesTheScreenAtTheNextRefresh() {
        val vm = screenWithTheCar()
        prefs.edit().clear().commit() // what a new key does
        vm.refresh()
        assertEquals(emptyList<String>(), listed(vm))
        assertNull(vm.ui.value.vehicle)
        assertTrue("Add a car opens, as after removing the only car", vm.ui.value.addCar)
    }

    @Test fun aCarThatIsOnlyUnreadableStaysOnTheScreen() {
        val vm = screenWithTheCar()
        val restore = garble("car:$vin")
        vm.refresh()
        assertEquals(listOf(vin), listed(vm))
        restore()
    }

    /** Requests for the customer id, and what the server answers them. */
    private val asked = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var answer: () -> Pair<Int, String> = { 200 to """[{"customer":"cust-2"}]""" }

    private fun customerServer() {
        no.lionflow.app.api.Http.testClient = okhttp3.OkHttpClient.Builder().addInterceptor { c ->
            val path = c.request().url.encodedPath
            val (code, body) = if (path.endsWith("car-associations")) { asked.incrementAndGet(); answer() }
                else 200 to if (path.endsWith("access_token")) """{"access_token":"a","refresh_token":"new","expires_in":3600}""" else "{}"
            okhttp3.Response.Builder().request(c.request()).protocol(okhttp3.Protocol.HTTP_1_1).code(code).message("x")
                .body(body.toResponseBody(null)).build()
        }.build()
        CarSources.init(store, { app.api.selectedVin }, { app.api.customerId }, { app.api.isSignedIn }, { app.api.blankStatus(BtVehicles.toVehicle(it)) })
    }

    private fun idle() = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    private fun waitFor(what: String, done: () -> Boolean) {
        repeat(500) { idle(); if (done()) return; Thread.sleep(10) }
        org.junit.Assert.fail("timeout: $what")
    }
    /** The open app of account 2, whose sign-in is still good; [id] false: its customer id is gone. */
    private fun screen(id: Boolean, car: String? = null): AppViewModel {
        app.secure.profile = "2"
        app.secure.put(StellantisApi.K_ACCESS, "a")
        app.secure.put(StellantisApi.K_EXPIRES, (System.currentTimeMillis() + 3_600_000).toString())
        if (!id) app.secure.put(StellantisApi.K_CUSTOMER, null)
        if (car != null) app.secure.put(StellantisApi.K_VEHICLES, """[{"id":"1","vin":"$car"}]""")
        return AppViewModel(app).also { idle() }
    }
    private fun refreshed(vm: AppViewModel) { waitFor("refresh") { !vm.ui.value.refreshing }; vm.refresh(); waitFor("refresh") { !vm.ui.value.refreshing }; repeat(20) { idle(); Thread.sleep(10) } }

    @Test fun theRefreshDoesNotWaitForTheCustomerId() {
        customerServer()
        val release = java.util.concurrent.CountDownLatch(1)
        answer = { release.await(10, java.util.concurrent.TimeUnit.SECONDS); 200 to """[{"customer":"cust-2"}]""" }
        val vm = screen(id = false, car = "VF3ONLINE00000001")
        waitFor("status") { vm.ui.value.status != null }
        assertEquals(1, asked.get())
        assertNull(app.api.customerId)
        vm.refresh(); idle()
        assertEquals("never two at the same time", 1, asked.get())
        release.countDown()
        waitFor("id") { vm.canAddBtCars }
    }

    @Test fun aCustomerIdThatIsThereIsNotAskedFor() {
        customerServer()
        refreshed(screen(id = true))
        assertEquals(0, asked.get())
    }

    @Test fun anAccountWithoutACustomerIdIsAskedOnce() {
        customerServer()
        answer = { 200 to "[]" }
        val vm = screen(id = false)
        refreshed(vm); refreshed(vm)
        assertEquals(1, asked.get())
    }

    @Test fun aFailedLoadIsTriedAgainAtALaterRefresh() {
        customerServer()
        answer = { 500 to "{}" }
        val vm = screen(id = false)
        refreshed(vm)
        assertFalse(vm.canAddBtCars)
        answer = { 200 to """[{"customer":"cust-2"}]""" }
        refreshed(vm)
        assertTrue(vm.canAddBtCars)
    }

    @Test fun theCarShowsOnceTheCustomerIdIsBack() {
        customerServer()
        val vm = screen(id = false)
        refreshed(vm)
        assertEquals(listOf(vin), listed(vm))
    }

    @Test fun afterANewKeyTheCarCanBeAddedAgainWithoutSigningOut() {
        val vm = screenWithTheCar()
        server { keys.clear() }
        runBlocking { app.api.renewProfile("2", "opel", "DE") }
        customerServer()
        assertNull(app.api.customerId)
        // What a screen does: it draws again only when what it read has changed.
        val canAdd = androidx.compose.runtime.derivedStateOf { vm.canAddBtCars }
        assertFalse(canAdd.value)
        vm.refresh()
        waitFor("id") { app.api.customerId != null }
        waitFor("screen") { androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications(); canAdd.value }
        assertTrue(vm.addBluetoothCar(car))
        assertEquals(listOf(vin), listed(vm))
    }

    @org.junit.After fun realClient() { no.lionflow.app.api.Http.testClient = null }
}

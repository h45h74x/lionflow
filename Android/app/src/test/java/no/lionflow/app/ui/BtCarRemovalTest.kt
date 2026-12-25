package no.lionflow.app.ui

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import no.lionflow.app.data.SettingsStore
import java.io.File
import no.lionflow.app.api.StellantisApi
import no.lionflow.app.api.Vehicle
import no.lionflow.app.bluetooth.*
import no.lionflow.app.model.ChargeLog
import no.lionflow.app.model.ChargePower
import no.lionflow.app.model.Trip
import no.lionflow.app.model.TripEdits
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

/** Fails one preferences write, or lets the process die at it: every later write is then lost too. */
class FaultApp : SwitchTestApp() {
    var count = 0; var failAt = 0; var death = false; var dead = false
    class Died : Error()
    fun arm(at: Int, die: Boolean) { count = 0; failAt = at; death = die; dead = false }

    private fun fails(): Boolean {
        if (dead) throw Died()
        if (++count != failAt) return false
        if (death) { dead = true; throw Died() }
        return true
    }

    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
        val real = super.getSharedPreferences(name, mode)
        return object : SharedPreferences by real {
            override fun edit(): SharedPreferences.Editor {
                val e = real.edit()
                return object : SharedPreferences.Editor {
                    override fun putString(k: String, v: String?) = also { e.putString(k, v) }
                    override fun putStringSet(k: String, v: MutableSet<String>?) = also { e.putStringSet(k, v) }
                    override fun putInt(k: String, v: Int) = also { e.putInt(k, v) }
                    override fun putLong(k: String, v: Long) = also { e.putLong(k, v) }
                    override fun putFloat(k: String, v: Float) = also { e.putFloat(k, v) }
                    override fun putBoolean(k: String, v: Boolean) = also { e.putBoolean(k, v) }
                    override fun remove(k: String) = also { e.remove(k) }
                    override fun clear() = also { e.clear() }
                    override fun commit(): Boolean { val fail = fails(); return e.commit() && !fail }
                    override fun apply() { fails(); e.apply() }
                }
            }
        }
    }
}

/** "Remove car and its data" leaves nothing of the car behind, and nothing of another car goes with it. */
@RunWith(RobolectricTestRunner::class)
@Config(application = FaultApp::class, sdk = [34])
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
class BtCarRemovalTest {
    private val app get() = RuntimeEnvironment.getApplication() as FaultApp
    private val gone = "VF3SAMPLE00000000"
    private val kept = "VF3OTHER000000001"
    private val store get() = CarSources.store()
    private val backup get() = SecureBtStorage(app, TripBackup.FILE)
    private lateinit var vm: AppViewModel
    private fun car(vin: String) = BtCar(vin, "c", BtEnergy.Petrol, "00:11:22:33:44:55", BtFeature.values().toSet(), "c1", "", "peugeot", "NO")
    private fun tail(vin: String) = vin.takeLast(6)
    private fun ids(vin: String) = listOf("cea-1-${tail(vin)}", "car-${tail(vin)}", "srv-${tail(vin)}", "myp-${tail(vin)}-1")
    private fun prefs(name: String) = app.getSharedPreferences(name, Context.MODE_PRIVATE)
    private fun photo(vin: String) = File(app.filesDir, "car_photo_$vin.jpg")
    private fun history(vin: String) = File(app.filesDir, "trip-history/$vin.json")
    private fun lastStatus(vin: String) = File(app.filesDir, "last_status_$vin.json")

    private fun fill(vin: String) {
        store.add(car(vin)); store.saveToken(vin, "{}")
        store.merge(vin, listOf(JSONObject().put("id", "cea-1-${tail(vin)}").put("distance", 1.0)), "{}", 1); store.markSeen(vin, 5)
        TripBackup(backup).save(vin, FakeCar.trip(1))
        photo(vin).writeText("p")
        history(vin).apply { parentFile!!.mkdirs() }.writeText("""[{"id":"srv-${tail(vin)}"}]""")
        lastStatus(vin).writeText("{}")
        app.settings.setPhotoFor(vin, photo(vin).absolutePath + "?1"); app.settings.setNameFor(vin, "n")
        app.settings.setMildHybridOverride(vin, true); app.settings.setPlugInSeen(vin)
        prefs("charge_log").edit().putString("sessions_$vin", "[]").putFloat("healthKwh_$vin", 1f).commit()
        prefs("charge_samples").edit().putFloat("kmPerPct_$vin", 2f)
            .putString("ctTrips_$vin", """[{"id":"car-${tail(vin)}","start":1,"end":2,"km":1}]""").commit()
    }

    @Before fun setUp() {
        BtSession.reset()
        no.lionflow.app.api.Http.testClient = okhttp3.OkHttpClient.Builder().addInterceptor { throw java.io.IOException("offline") }.build()
        store.all().forEach { store.remove(it.vin) }
        app.secure.put(StellantisApi.K_REFRESH, "r", "")
        app.secure.put(StellantisApi.K_CUSTOMER, "c1", "")
        ChargePower.init(app, app.settings, null); ChargeLog.init(app, null)
        fill(gone); fill(kept)
        val all = ids(gone) + ids(kept)
        app.settings.importedTripsJson = JSONArray(listOf(gone, kept).map { JSONObject().put("id", "myp-${tail(it)}-1").put("start", 1).put("end", 2).put("km", 1) }).toString()
        app.settings.tripEditsJson = TripEdits("").also { e -> all.forEach { e.edits[it] = TripEdits.Edit(km = 2.0) } }.toJson()
        app.api.selectedVin = gone
        vm = AppViewModel(app as Application)
        settle(vm)
        val tag = vm.tags.create("Work", 0).id
        all.forEach { vm.tags.set(Trip(it, 1, 2, 1.0, null, null, null, null), tag) }
    }
    @org.junit.After fun realClient() { no.lionflow.app.api.Http.testClient = null }

    private fun remove() { vm.removeBluetoothCar(gone); settle(vm) }
    private fun imported() = JSONArray(app.settings.importedTripsJson).let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("id") } }
    private fun marked() = vm.tags.data.marks.keys
    private fun edited() = TripEdits(app.settings.tripEditsJson).edits.keys
    private fun prefKeys(vin: String) = listOf("lf_settings", "charge_log", "charge_samples").flatMap { prefs(it).all.keys }.filter { it.endsWith("_$vin") }.sorted()
    private fun backups(vin: String) = backup.keys().filter { it.startsWith("trip|$vin|") }
    private fun files(vin: String) = listOf(photo(vin), history(vin), lastStatus(vin)).filter { it.exists() }

    @Test fun nothingOfTheCarStays() {
        val othersKeys = prefKeys(kept)
        remove()
        assertNull(store.get(gone)); assertNull(store.snapshot(gone)); assertNull(store.token(gone)); assertNull(store.seenAt(gone))
        assertEquals(emptyList<String>(), backups(gone))
        assertEquals(emptyList<File>(), files(gone))
        assertEquals(emptyList<String>(), prefKeys(gone))
        assertEquals(listOf("myp-${tail(kept)}-1"), imported())
        assertEquals(ids(kept).toSet(), edited())
        assertEquals(ids(kept).toSet(), marked())
        assertFalse(app.api.selectedVin == gone)
        assertEquals("the other car keeps everything", othersKeys, prefKeys(kept))
        assertEquals(1, backups(kept).size); assertEquals(3, files(kept).size); assertNotNull(store.snapshot(kept))
    }

    @Test fun anOnlineCarWithTheSameVinKeepsItsData() {
        app.secure.put(StellantisApi.K_VEHICLES, JSONArray().put(Vehicle("1", gone, "Fuel", "Peugeot", null, null).toJson()).toString(), "")
        val keys = prefKeys(gone)
        remove()
        assertNull(store.get(gone))
        assertEquals("the raw copies are the Bluetooth car's", emptyList<String>(), backups(gone))
        assertEquals(3, files(gone).size)
        assertEquals(keys, prefKeys(gone))
        assertTrue("myp-${tail(gone)}-1" in imported())
        val own = ids(gone).filter { it.startsWith("cea-") }
        assertTrue(edited().containsAll(ids(gone) - own)); assertTrue(marked().containsAll(ids(gone) - own))
        assertTrue("its own trips' notes go", own.none { it in edited() || it in marked() })
    }

    @Test fun aDeletionThatFailsIsToldAndCanBeRepeated() {
        history(gone).delete(); File(history(gone), "stuck").apply { parentFile!!.mkdirs() }.writeText("x") // can't be deleted
        remove()
        assertEquals("Couldn't remove all of this car's data. Try again.", vm.ui.value.message)
        assertNotNull("the car stays, to try again", store.get(gone))
        assertNotNull(store.snapshot(gone))
        assertTrue(vm.ui.value.vehicles.any { it.vin == gone })
        File(history(gone), "stuck").delete()
        vm.clearMessage()
        remove()
        assertEquals("a folder where the history was: its trips could not be told", mayRemain, vm.ui.value.message)
        assertNull(store.get(gone))
        assertEquals(emptyList<String>(), prefKeys(gone)); assertEquals(emptyList<File>(), files(gone))
    }

    @Test fun noRawCopyFollowsTheRemoval() {
        BtWiring.backupTrip(TripBackup(backup), gone, FakeCar.trip(2))
        remove()
        assertThrows(Exception::class.java) { BtWiring.backupTrip(TripBackup(backup), gone, FakeCar.trip(3)) }
        assertEquals(emptyList<String>(), backups(gone))
    }

    private fun garble(file: String, match: (String) -> Boolean) {
        val e = prefs(file).edit()
        prefs(file).all.keys.filter(match).forEach { e.putString(it, "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA") }
        e.commit()
    }

    /** A trip whose id only the raw copy still tells once the snapshot is damaged. */
    private fun noted(): String {
        val id = CeaTrip.from(FakeCar.trip(1))!!.trip.getString("id")
        app.settings.tripEditsJson = TripEdits(app.settings.tripEditsJson).also { it.edits[id] = TripEdits.Edit(km = 2.0) }.toJson()
        vm.tags.set(Trip(id, 1, 2, 1.0, null, null, null, null), vm.tags.create("Work", 0).id)
        return id
    }
    private val mayRemain = "The car was removed. Some of its data may remain."

    @Test fun aCarWithADamagedSnapshotIsStillRemoved() {
        val id = noted()
        garble(SecureBtStorage.FILE) { it == "snap:$gone" }
        remove()
        assertEquals(mayRemain, vm.ui.value.message)
        assertNull(store.get(gone))
        assertEquals(emptyList<String>(), backups(gone)); assertEquals(emptyList<File>(), files(gone)); assertEquals(emptyList<String>(), prefKeys(gone))
        assertFalse("its id is in the raw copy", id in edited() || id in marked())
        for (other in listOf("car-${tail(gone)}", "srv-${tail(gone)}", "myp-${tail(gone)}-1")) assertFalse(other, other in edited() || other in marked())
        assertTrue("only the snapshot named it", "cea-1-${tail(gone)}" in edited())
        assertNotNull(store.snapshot(kept))
    }

    @Test fun aCarWithDamagedSnapshotAndRawCopiesIsStillRemoved() {
        val id = noted()
        garble(SecureBtStorage.FILE) { it == "snap:$gone" }
        garble(TripBackup.FILE) { it.startsWith("trip|$gone|") }
        remove()
        assertEquals(mayRemain, vm.ui.value.message)
        assertNull(store.get(gone))
        assertEquals(emptyList<String>(), backups(gone))
        assertTrue(id in edited())
    }

    private fun wipe() {
        app.arm(0, false); BtSession.reset()
        listOf("lf_settings", "lf_secure", SecureBtStorage.FILE, TripBackup.FILE, "charge_log", "charge_samples").forEach { prefs(it).edit().clear().commit() }
        app.filesDir.listFiles()?.forEach { it.deleteRecursively() }
        app.settings = SettingsStore(app)
    }

    private fun residue() = buildList {
        if (store.get(gone) != null || store.snapshot(gone) != null || store.token(gone) != null || store.seenAt(gone) != null) add("store")
        addAll(backups(gone)); addAll(files(gone).map { it.name }); addAll(prefKeys(gone))
        addAll(ids(gone).filter { it in edited() }.map { "edit $it" })
        addAll(ids(gone).filter { it in marked() }.map { "tag $it" })
        addAll(imported().filter { tail(gone) in it })
        if (app.api.selectedVin == gone) add("selected")
    }

    /** At every write of the removal in turn: it fails, or the app dies there. Removing once more leaves nothing. */
    @Test fun aRemovalThatStopsAnywhereLeavesNothingAfterASecondOne() {
        for (die in listOf(false, true)) {
            var at = 0
            do {
                at++
                wipe(); setUp()
                app.arm(at, die)
                try { vm.removeBluetoothCar(gone) } catch (_: FaultApp.Died) {}
                val reached = app.count >= at
                app.arm(0, false); BtSession.reset()
                app.settings = SettingsStore(app)
                ChargePower.init(app, app.settings, null)
                vm = AppViewModel(app as Application); settle(vm)
                if (store.get(gone) != null) remove()
                assertEquals("write $at, die $die", emptyList<String>(), residue())
                assertNotNull(store.get(kept))
            } while (reached)
            assertTrue("every write was tried: $at", at > 8)
        }
    }

    private fun everything() = listOf("lf_settings", "lf_secure", SecureBtStorage.FILE, TripBackup.FILE, "charge_log", "charge_samples")
        .associateWith { HashMap(prefs(it).all) } to app.filesDir.walkTopDown().filter { it.isFile }.map { it.path to it.readText() }.toMap()

    @Test fun aKeyStoreThatDoesNotAnswerKeepsEverything() {
        val before = everything()
        lookupFails = { true }
        try { vm.removeBluetoothCar(gone) } finally { lookupFails = { false } }
        settle(vm)
        assertEquals("Couldn't remove all of this car's data. Try again.", vm.ui.value.message)
        assertEquals(before, everything())
    }

    @Test fun aDamagedRecordIsRepairedByAddingTheCarAgain() {
        garble(SecureBtStorage.FILE) { it == "car:$gone" }
        val before = everything()
        lookupFails = { true }
        try { assertFalse(vm.addBluetoothCar(car(gone))) } finally { lookupFails = { false } }
        assertEquals("Couldn't save on this phone", vm.ui.value.message)
        assertEquals(before, everything())
        assertTrue(vm.addBluetoothCar(car(gone)))
        assertNotNull(store.get(gone))
    }

    @Test fun aDamagedVehicleListKeepsWhatAnOnlineCarCouldShare() {
        app.settings.saveAccounts(listOf(SettingsStore.Account("", "peugeot", "NO"), SettingsStore.Account("a2", "peugeot", "NO")))
        app.secure.put(StellantisApi.K_VEHICLES, "[]", "a2")
        garble("lf_secure") { it == "a2@${StellantisApi.K_VEHICLES}" }
        val keys = prefKeys(gone)
        remove()
        assertEquals(mayRemain, vm.ui.value.message)
        assertNull(store.get(gone)); assertEquals(emptyList<String>(), backups(gone))
        assertEquals(keys, prefKeys(gone)); assertEquals(3, files(gone).size)
        assertTrue("myp-${tail(gone)}-1" in imported())
        assertFalse("cea-1-${tail(gone)}" in edited() || "cea-1-${tail(gone)}" in marked())
        assertTrue("srv-${tail(gone)}" in edited() && "srv-${tail(gone)}" in marked())
    }

    @Test fun aCorruptHistoryIsSaid() {
        history(gone).writeText("[{broken")
        remove()
        assertEquals(mayRemain, vm.ui.value.message)
        assertEquals(emptyList<File>(), files(gone))
    }

    @Test fun corruptReportsAreSaid() {
        prefs("charge_samples").edit().putString("ctTrips_$gone", "[{broken").commit()
        remove()
        assertEquals(mayRemain, vm.ui.value.message)
        assertNull(store.get(gone))
    }

    @Test fun theNameGoesWithTheLastCar() {
        store.remove(kept)
        vm = AppViewModel(app as Application); settle(vm)
        app.settings.update { it.copy(carName = "My own name") }
        remove()
        assertNull(vm.ui.value.vehicle)
        assertEquals("My Peugeot", app.settings.value.carName)
    }

    @Test fun aCarWithEveryEntryDamagedIsRemoved() {
        garble(SecureBtStorage.FILE) { true }
        garble(TripBackup.FILE) { true }
        remove()
        assertEquals(mayRemain, vm.ui.value.message)
        assertFalse(prefs(SecureBtStorage.FILE).contains("car:$gone"))
    }

    @Test fun aHistoryThatIsAFolderIsSaid() {
        history(gone).delete(); history(gone).mkdirs()
        remove()
        assertEquals(mayRemain, vm.ui.value.message)
        assertNull(store.get(gone))
    }

    /** The n-th key lookup of a removal fails, or all from it on: refused with nothing changed, or all of the car goes. */
    @Test fun aKeyStoreFaultDuringTheReadsLosesNothingByHalves() {
        for (once in listOf(true, false)) for (list in listOf(false, true)) for (open in listOf(gone, kept)) {
            var n = 0
            var refused = 0
            do {
                n++
                wipe(); setUp()
                if (list) app.secure.put(StellantisApi.K_VEHICLES, JSONArray().put(Vehicle("2", "VF3SERVER00000002", "Fuel", "Peugeot", null, null).toJson()).toString(), "")
                app.api.selectedVin = open
                vm = AppViewModel(app as Application); settle(vm)
                val before = everything()
                var calls = 0
                lookupFails = { (++calls).let { if (once) it == n else it >= n } }
                try { vm.removeBluetoothCar(gone) } finally { lookupFails = { false } }
                val reached = calls >= n
                val message = vm.ui.value.message
                settle(vm)
                val at = "lookup $n once=$once list=$list open=${open == gone}"
                if (store.get(gone) != null) {
                    refused++
                    assertEquals(at, "Couldn't remove all of this car's data. Try again.", message)
                    assertEquals(at, before, everything())
                } else assertEquals(at, emptyList<String>(), residue())
            } while (reached)
            assertTrue("lookups were faulted", n > 3)
            // A single fault is read over again; a key store that stays down refuses.
            assertEquals("once=$once list=$list", !once, refused > 0)
        }
    }
}

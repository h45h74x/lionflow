package no.lionflow.app.ui

import android.app.Application
import android.content.SharedPreferences
import android.os.Looper
import java.io.File
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.Job
import no.lionflow.app.api.AuthExpiredException
import no.lionflow.app.api.StellantisApi
import no.lionflow.app.bluetooth.*
import no.lionflow.app.data.SettingsStore
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** "Add a car" with a MyPeugeot export, as the screen drives it. */
@RunWith(RobolectricTestRunner::class)
@Config(application = SwitchTestApp::class, sdk = [34])
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
class AddCarFlowTest {
    private val app get() = RuntimeEnvironment.getApplication() as SwitchTestApp
    private val vin = "VF3SAMPLE00000000"
    private val sample = File("src/test/resources/myp/sample.myp").readText()
    private val store get() = CarSources.store()
    private lateinit var vm: AppViewModel
    private lateinit var real: SettingsStore
    private var diskWorks = true

    @Before fun setUp() {
        // no request leaves the test: a refused invented token would sign the app out at random
        no.lionflow.app.api.Http.testClient = okhttp3.OkHttpClient.Builder().addInterceptor { throw java.io.IOException("offline") }.build()
        BtSession.reset()
        store.all().forEach { store.remove(it.vin) }
        app.secure.put(StellantisApi.K_REFRESH, "r", "")
        app.secure.put(StellantisApi.K_CUSTOMER, "c1", "")
        val prefs = app.getSharedPreferences("lf_settings", 0)
        real = app.settings
        app.settings = SettingsStore(object : SharedPreferences by prefs {
            override fun edit(): SharedPreferences.Editor {
                val e = prefs.edit()
                return object : SharedPreferences.Editor by e {
                    override fun putString(key: String?, value: String?) = also { e.putString(key, value) }
                    override fun commit() = e.commit() && diskWorks
                }
            }
        })
        vm = AppViewModel(app as Application)
        settle(vm)
        vm.openAddCar()
        vm.addCar.edit { it.copy(connection = Connection.Bluetooth, deviceAddress = "00:00:00:00:00:00", name = "Mine", features = setOf(BtFeature.Trips)) }
    }
    @After fun tearDown() { app.settings = real; no.lionflow.app.api.Http.testClient = null }

    private fun finish(job: Job?) {
        val end = System.currentTimeMillis() + 10_000
        while (job != null && !job.isCompleted && System.currentTimeMillis() < end) { settle(vm); Thread.sleep(5) }
        assertTrue("finished", job?.isCompleted != false)
        settle(vm)
    }
    private fun pick(text: String = sample) = finish(vm.addCar.read { text })
    private fun imported() = JSONArray(app.settings.importedTripsJson).length()
    private val form get() = vm.addCar.state
    private val open get() = vm.ui.value.addCar

    @Test fun saveIsOffWhileTheFileIsReadAndThenImportsIt() {
        val gate = CountDownLatch(1)
        vm.addCar.edit { it.copy(vin = vin) }
        val read = vm.addCar.read { gate.await(); sample }
        assertTrue(form.reading)
        assertNull(vm.addCar.save())
        assertNull("nothing is saved without the file", store.get(vin))
        gate.countDown()
        finish(read)
        assertFalse(form.reading)
        finish(vm.addCar.save())
        assertEquals(3, imported())
        assertFalse(open)
        assertNull(vm.addCar.entries)
    }

    @Test fun aFailedImportKeepsTheScreenAndSaveTriesAgain() {
        pick()
        diskWorks = false
        finish(vm.addCar.save())
        assertTrue(open)
        assertEquals("Couldn't save on this phone", vm.ui.value.message)
        assertTrue(form.failed)
        assertFalse(form.saving)
        assertEquals("Mine", form.name)
        assertEquals(setOf(BtFeature.Trips), form.features)
        assertEquals(3, form.file?.rows?.size)
        diskWorks = true
        finish(vm.addCar.save())
        assertFalse(open)
        assertEquals(listOf(vin), store.all().map { it.vin })
        assertEquals(3, imported())
        assertNull(vm.addCar.entries)
    }

    @Test fun saveStartsOnlyOneImport() {
        pick()
        val first = vm.addCar.save()
        assertTrue(form.saving)
        assertTrue("the screen stays while it imports", open)
        assertNull(vm.addCar.save())
        finish(first)
        assertFalse(open)
    }

    @Test fun cancelForgetsTheEntriesAlsoWhileTheFileIsRead() {
        val gate = CountDownLatch(1)
        val read = vm.addCar.read { gate.await(); sample }
        vm.closeAddCar()
        gate.countDown()
        finish(read)
        assertNull(vm.addCar.entries)
    }

    /** Every language has the screen's texts, and no shorter template catches them. */
    @Test fun theNewTextsAreTranslated() {
        val lines = app.assets.open("l10n-bluetooth.tsv").bufferedReader().readLines()
        val langs = lines[0].split('\t')
        try {
            for (text in listOf("Reading the file…", "The car was added, but the import did not finish. Tap Save to try again.",
                "This export is for another car (VIN {0}). The car will be added without the import.",
                "The car was added without the import: the export is for another car.",
                AddCarModel.ONLINE_CAR)) {
                val row = lines.single { it.startsWith(text + "\t") }.split('\t')
                for (i in 1 until langs.size) {
                    no.lionflow.app.ui.l10n.L10n.setPreference(langs[i])
                    assertEquals(langs[i], row[i].replace("{0}", "71"), no.lionflow.app.ui.l10n.L10n.tr(text.replace("{0}", "71")))
                }
            }
        } finally { no.lionflow.app.ui.l10n.L10n.setPreference("en") }
    }

    @Test fun aFileOfAnotherCarAddsTheCarWithoutTheImport() {
        val typed = "VF3TYPED000000001"
        vm.addCar.edit { it.copy(vin = typed) }
        pick()
        assertEquals(typed, form.vin)
        assertEquals(vin, AddCarModel.otherCar(form))
        finish(vm.addCar.save())
        assertFalse(open)
        assertEquals(listOf(typed), store.all().map { it.vin })
        assertEquals(0, imported())
        assertEquals("The car was added without the import: the export is for another car.", vm.ui.value.message)
    }

    private val second get() = sample.replace(vin, "VF3SAMPLE00999999")

    @Test fun theVinFollowsASecondPickAndATypedOneStays() {
        pick(); pick(second)
        assertEquals("VF3SAMPLE00999999", form.vin)
        vm.addCar.edit { it.copy(vin = vin) }
        pick(second)
        assertEquals(vin, form.vin)
    }

    @Test fun aSecondPickDuringAReadWins() {
        val gate = CountDownLatch(1)
        val first = vm.addCar.read { gate.await(); sample }
        val next = vm.addCar.read { second }
        assertTrue("started", next != null)
        finish(next)
        gate.countDown()
        finish(first)
        assertEquals("VF3SAMPLE00999999", form.file?.cars?.single()?.vin)
        assertFalse(form.reading)
    }

    @Test fun aBrokenFileTakesTheGoodOneWithIt() {
        for (bad in listOf<String?>(sample.dropLast(9), null)) {
            pick()
            vm.clearMessage()
            finish(vm.addCar.read { bad })
            assertNull(form.file)
            assertEquals("", form.vin)
            assertEquals("Couldn't read that file", vm.ui.value.message)
        }
    }

    @Test fun duringAnImportNoPickAndNoOtherVin() {
        pick()
        val job = vm.addCar.save()
        assertNull(vm.addCar.read { second })
        vm.addCar.edit { it.copy(vin = "VF3TYPED000000001") }
        assertEquals(vin, form.vin)
        finish(job)
    }

    private fun sessionExpired() {
        AppViewModel::class.java.getDeclaredMethod("sessionExpired", AuthExpiredException::class.java)
            .apply { isAccessible = true }.invoke(vm, AuthExpiredException("x"))
    }
    private val leaving: List<Pair<String, () -> Unit>> = listOf(
        "sign out" to { vm.signOut() }, "session expired" to { sessionExpired() }, "add account" to { vm.addAccount() },
        "switch account" to {
            app.secure.put(StellantisApi.K_REFRESH, "r", "a2"); app.secure.put(StellantisApi.K_CUSTOMER, "c2", "a2")
            app.settings.saveAccounts(app.settings.accounts() + SettingsStore.Account("a2", "peugeot", "NO"))
            vm.switchTo("a2", null)
        },
        "demo exit" to { vm.exitDemo() },
    )
    private fun again() {
        tearDown(); app.api.switchProfile(""); app.settings.saveAccounts(emptyList()); app.settings.activeAccount = ""
        app.settings.importedTripsJson = "[]"; setUp()
    }

    @Test fun leavingTheAccountDropsTheEntries() {
        for ((how, leave) in leaving) {
            again(); pick()
            leave(); settle(vm)
            assertNull(how, vm.addCar.entries)
        }
    }

    @Test fun leavingTheAccountDuringAReadDropsItsFile() {
        for ((how, leave) in leaving) {
            again()
            val gate = CountDownLatch(1)
            val read = vm.addCar.read { gate.await(); sample }
            leave()
            gate.countDown(); finish(read)
            assertNull(how, vm.addCar.entries)
        }
    }

    /** At each step of the import: the form is gone, a newer screen stays, and the car has all of the import or nothing. */
    @Test fun leavingTheAccountDuringAnImport() {
        val looper = org.robolectric.Shadows.shadowOf(Looper.getMainLooper())
        for ((how, leave) in leaving) {
          var leftAt = 0
          for (step in 0..5) {
            again(); pick()
            val job = checkNotNull(vm.addCar.save()) { "$how, step $step: not saved, ${vm.addCar.entries?.copy(file = null)} ${vm.ui.value.message} ${store.all().size}" }
            var tasks = 0; var left = false
            val end = System.currentTimeMillis() + 10_000
            while (!job.isCompleted && System.currentTimeMillis() < end) {
                Thread.sleep(30)
                if (!left && tasks == step) {
                    left = true; leave()
                    vm.openAddCar(); vm.addCar.edit { it.copy(name = "Next") }
                }
                if (!looper.isIdle) { looper.runOneTask(); tasks++ }
            }
            finish(job)
            if (!left) continue
            leftAt++
            val at = "$how, step $step"
            assertEquals(at, "Next", vm.addCar.entries?.name)
            assertTrue(at, open)
            assertNull(at, vm.addCar.entries?.file)
            val status = store.snapshot(vin)?.statusJson != null
            assertEquals("$at, imports=${imported()} status=$status", imported() > 0, status)
          }
          assertTrue("$how never left during the import", leftAt > 0)
        }
    }

    @Test fun aCustomerIdThatArrivesWithTheFormOpenKeepsTheEntries() {
        vm.addCar.drop()
        app.secure.put(StellantisApi.K_CUSTOMER, null, "")
        vm.addCar.edit { it.copy(connection = Connection.Bluetooth, vin = vin, deviceAddress = "00:00:00:00:00:00") }
        app.secure.put(StellantisApi.K_CUSTOMER, "c1", "")
        finish(vm.addCar.save())
        assertEquals("c1", store.get(vin)?.customerId)
    }

    @Test fun saveRefusesEntriesMadeForAnotherAccount() {
        pick()
        // another part of the app signed in someone else: nothing told the view model
        app.secure.put(StellantisApi.K_CUSTOMER, "c2", "")
        assertNull(vm.addCar.save())
        assertTrue(store.all().isEmpty())
        assertNull(vm.addCar.entries)
        assertFalse("the screen closes", open)
        assertEquals(0, imported())
    }

    @Test fun aCustomerIdThatCantBeReadAtSaveKeepsTheEntries() {
        pick()
        app.secure.put(StellantisApi.K_CUSTOMER, null, "") // the key store fails for a moment
        assertNull(vm.addCar.save())
        assertTrue("the screen stays", open)
        assertEquals("Mine", vm.addCar.entries?.name)
        assertEquals(3, vm.addCar.entries?.file?.rows?.size)
        assertTrue(store.all().isEmpty())
        assertEquals(0, imported())
        app.secure.put(StellantisApi.K_CUSTOMER, "c1", "")
        finish(vm.addCar.save())
        assertEquals("c1", store.get(vin)?.customerId)
        assertEquals(3, imported())
        assertFalse(open)
    }

    private fun online(account: String, customer: String, car: String = vin) {
        app.settings.saveAccounts(listOf(SettingsStore.Account("", "peugeot", "NO"), SettingsStore.Account("a2", "peugeot", "NO")))
        app.secure.put(StellantisApi.K_CUSTOMER, customer, account)
        app.secure.put(StellantisApi.K_VEHICLES, JSONArray().put(no.lionflow.app.api.Vehicle("1", car, "Fuel", "Peugeot", null, null).toJson()).toString(), account)
    }
    private val ready get() = form.copy(vin = form.vin.trim())

    @Test fun aCarThatIsOnlineCantBeAddedOverBluetooth() {
        online("", "c1")
        vm.addCar.edit { it.copy(vin = vin.lowercase()) }
        assertTrue(vm.isOnlineCar(ready.vin))
        assertFalse(vm.canAddBtCar(ready))
        assertNull(vm.addCar.save())
        assertFalse("the last guard", vm.addBluetoothCar(ready))
        assertEquals(AddCarModel.ONLINE_CAR, vm.ui.value.message)
        assertNull(store.get(vin))
    }

    @Test fun aPickedExportOfAnOnlineCarIsNotImportedHere() {
        online("", "c1")
        pick()
        assertEquals(vin, form.vin)
        assertFalse(vm.canAddBtCar(ready))
        assertNull(vm.addCar.save())
        assertEquals(0, imported())
    }

    @Test fun anOnlineCarOnAnotherAccountOfTheSameCustomerCounts() {
        online("a2", "c1")
        vm.addCar.edit { it.copy(vin = vin) }
        assertFalse(vm.canAddBtCar(ready))
    }

    @Test fun anotherCustomersOnlineCarDoesNotCount() {
        online("a2", "c2")
        vm.addCar.edit { it.copy(vin = vin) }
        assertTrue(vm.canAddBtCar(ready))
    }

    @Test fun aVehicleListThatCantBeReadBlocksNothing() {
        online("", "c1")
        app.getSharedPreferences("lf_secure", 0).edit().putString(StellantisApi.K_VEHICLES, "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA").commit()
        vm.addCar.edit { it.copy(vin = vin) }
        assertTrue(vm.canAddBtCar(ready))
        app.secure.put(StellantisApi.K_VEHICLES, "[broken", "")
        assertFalse(vm.isOnlineCar(vin))
    }

    @Test fun aDamagedRecordOfACarThatIsAlsoOnlineIsRepairedAndCanThenGo() {
        vm.addCar.edit { it.copy(vin = vin) }
        finish(vm.addCar.save())
        online("", "c1")
        app.settings.setNameFor(vin, "shared")
        app.getSharedPreferences(SecureBtStorage.FILE, 0).edit().putString("car:$vin", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA").commit()
        assertNull(store.get(vin))
        vm.openAddCar()
        vm.addCar.edit { it.copy(connection = Connection.Bluetooth, deviceAddress = "00:00:00:00:00:00", vin = vin) }
        assertTrue(vm.canAddBtCar(ready))
        finish(vm.addCar.save())
        assertEquals(vin, store.get(vin)?.vin)
        vm.removeBluetoothCar(vin)
        settle(vm)
        assertTrue(store.vins().isEmpty())
        assertEquals("shared", app.settings.nameFor(vin))
    }

    @Test fun theListsAreReadOncePerVinAndTheGuardReadsAgain() {
        vm.addCar.edit { it.copy(vin = vin) }
        assertTrue(vm.canAddBtCar(ready))
        online("", "c1")
        assertTrue("the answer for this VIN is kept", vm.canAddBtCar(ready))
        assertFalse(vm.showsOnlineCar(vin))
        assertFalse(vm.addBluetoothCar(ready))
        assertNull(store.get(vin))
        vm.closeAddCar()
        assertTrue("read again for a new form", vm.showsOnlineCar(vin))
    }

    @Test fun anotherCustomersBluetoothCarIsNotTakenOverWhenItIsOnline() {
        val theirs = BtCar(vin, "theirs", BtEnergy.Petrol, "00:00:00:00:00:00", emptySet(), "c2", "a2", "peugeot", "NO")
        store.add(theirs)
        online("", "c1")
        vm.addCar.edit { it.copy(vin = vin) }
        assertFalse(vm.canAddBtCar(ready))
        assertFalse(vm.addBluetoothCar(ready))
        assertEquals(theirs, store.get(vin))
    }

    @Test fun aRefusalByTheGuardTurnsSaveOffAndShowsTheHint() {
        vm.addCar.edit { it.copy(vin = vin) }
        val hint = androidx.compose.runtime.derivedStateOf { vm.showsOnlineCar(vin) }
        assertFalse(hint.value)
        assertTrue(vm.canAddBtCar(ready))
        online("", "c1")
        assertNull(vm.addCar.save())
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        assertFalse(vm.canAddBtCar(ready))
        assertTrue("the screen draws again", hint.value)
    }
}

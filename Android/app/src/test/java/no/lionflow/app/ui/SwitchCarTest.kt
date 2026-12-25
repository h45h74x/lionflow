package no.lionflow.app.ui

import android.app.Application
import android.os.Looper
import java.security.Key
import java.security.KeyStore
import java.security.Provider
import java.security.Security
import java.security.spec.AlgorithmParameterSpec
import javax.crypto.KeyGeneratorSpi
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import no.lionflow.app.LionFlowApp
import no.lionflow.app.api.RemoteControl
import no.lionflow.app.api.StellantisApi
import no.lionflow.app.bluetooth.*
import no.lionflow.app.data.SecureStore
import no.lionflow.app.data.SettingsStore
import no.lionflow.app.work.CampMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** An in-memory AndroidKeyStore, so SecureStore works under Robolectric. */
internal val keys = HashMap<String, SecretKey>()
/** Makes a lookup fail, as a Keystore fault does. */
internal var lookupFails: () -> Boolean = { false }
class Ks : java.security.KeyStoreSpi() {
    override fun engineGetKey(a: String, p: CharArray?): Key? =
        if (lookupFails()) throw java.security.UnrecoverableKeyException("down") else keys[a]
    override fun engineGetEntry(a: String, p: KeyStore.ProtectionParameter?) = keys[a]?.let { KeyStore.SecretKeyEntry(it) }
    override fun engineLoad(s: java.io.InputStream?, p: CharArray?) {}
    override fun engineStore(s: java.io.OutputStream?, p: CharArray?) {}
    override fun engineGetCertificateChain(a: String) = null
    override fun engineGetCertificate(a: String) = null
    override fun engineGetCreationDate(a: String) = null
    override fun engineSetKeyEntry(a: String, k: Key, p: CharArray?, c: Array<out java.security.cert.Certificate>?) {}
    override fun engineSetKeyEntry(a: String, k: ByteArray, c: Array<out java.security.cert.Certificate>?) {}
    override fun engineSetCertificateEntry(a: String, c: java.security.cert.Certificate) {}
    override fun engineDeleteEntry(a: String) {}
    override fun engineAliases() = java.util.Collections.enumeration(keys.keys)
    override fun engineContainsAlias(a: String) = a in keys
    override fun engineSize() = keys.size
    override fun engineIsKeyEntry(a: String) = a in keys
    override fun engineIsCertificateEntry(a: String) = false
    override fun engineGetCertificateAlias(c: java.security.cert.Certificate) = null
}
class Gen : KeyGeneratorSpi() {
    override fun engineInit(r: java.security.SecureRandom?) {}
    override fun engineInit(s: AlgorithmParameterSpec?, r: java.security.SecureRandom?) {}
    override fun engineInit(n: Int, r: java.security.SecureRandom?) {}
    override fun engineGenerateKey(): SecretKey = SecretKeySpec(ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }, "AES").also { keys["lionflow_master_key"] = it }
}
class Fake : Provider("AndroidKeyStore", 1.0, "fake") {
    init { put("KeyStore.AndroidKeyStore", Ks::class.java.name); put("KeyGenerator.AES", Gen::class.java.name) }
}

open class SwitchTestApp : LionFlowApp() {
    override fun onCreate() {
        Security.addProvider(Fake())
        settings = SettingsStore(this)
        no.lionflow.app.ui.l10n.L10n.init(this, "en")
        no.lionflow.app.ui.l10n.TimeFmt.setPreference(this, "24")
        secure = SecureStore(this)
        api = StellantisApi(this, secure, settings)
        BtWiring.init(this)
        remote = RemoteControl(api, secure)
        no.lionflow.app.model.ChargePower.init(this, settings, null)
        no.lionflow.app.model.ChargeLog.init(this, null)
    }
}

/** Runs the main looper until the trips, which are read in the background, are there. */
fun settle(vm: AppViewModel) {
    repeat(500) {
        shadowOf(Looper.getMainLooper()).idle()
        if (!vm.ui.value.tripsLoading) return
        Thread.sleep(10)
    }
    error("trips still loading")
}

@RunWith(RobolectricTestRunner::class)
@Config(application = SwitchTestApp::class, sdk = [34])
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
class SwitchCarTest {
    private val app get() = RuntimeEnvironment.getApplication() as SwitchTestApp
    private fun signIn(profile: String, customer: String) {
        app.secure.put(StellantisApi.K_REFRESH, "r", profile)
        app.secure.put(StellantisApi.K_CUSTOMER, customer, profile)
    }
    private fun car(vin: String, customer: String, profile: String) =
        BtCar(vin, "Car $vin", BtEnergy.Petrol, "00:00:00:00:00:00", BtFeature.values().toSet(), customer, profile, "Peugeot", "NO")

    @Test fun secondBtCarDoesNotShowFirstCarsTripsOrFuel() {
        signIn("", "c1")
        val store = CarSources.store()
        store.add(car("VIN0000000000000A", "c1", "")); store.add(car("VIN0000000000000B", "c1", ""))
        store.saveSnapshot("VIN0000000000000A", null,
            """[{"id":"a1","startedAt":"2026-01-01T10:00:00Z","stoppedAt":"2026-01-01T11:00:00Z","distance":10,"duration":3600,"endEnergies":[{"type":"Fuel","level":42}]}]""", 1)
        app.api.selectedVin = "VIN0000000000000A"
        val vm = AppViewModel(app as Application)
        shadowOf(Looper.getMainLooper()).idle()
        vm.loadTrips(); settle(vm)
        assertEquals(1, vm.ui.value.trips.size)
        vm.selectVehicle(vm.ui.value.vehicles.first { it.vin == "VIN0000000000000B" })
        settle(vm)
        assertEquals("car B has no trips", 0, vm.ui.value.trips.size)
        assertNull("car B shows no fuel level of car A", vm.ui.value.status?.fuelPct)
        vm.selectVehicle(vm.ui.value.vehicles.first { it.vin == "VIN0000000000000A" })
        settle(vm)
        assertEquals("fuel comes from car A's own trips at once", 42.0, vm.ui.value.status?.fuelPct)
    }

    @Test fun removingTheOnlyCarClearsItsTrips() {
        signIn("", "c1")
        val store = CarSources.store()
        store.all().forEach { store.remove(it.vin) }
        store.add(car("VIN0000000000000A", "c1", ""))
        store.saveSnapshot("VIN0000000000000A", null,
            """[{"id":"a1","startedAt":"2026-01-01T10:00:00Z","stoppedAt":"2026-01-01T11:00:00Z","distance":10,"duration":3600}]""", 1)
        app.api.selectedVin = "VIN0000000000000A"
        val vm = AppViewModel(app as Application)
        shadowOf(Looper.getMainLooper()).idle()
        vm.loadTrips(); settle(vm)
        assertEquals(1, vm.ui.value.trips.size)
        vm.removeBluetoothCar("VIN0000000000000A")
        settle(vm)
        assertNull(vm.ui.value.vehicle)
        assertEquals(0, vm.ui.value.trips.size)
    }

    @Test fun switchToBtCarOnOtherAccountTakesItsName() {
        signIn("", "c1"); signIn("x", "c2")
        app.settings.saveAccounts(listOf(SettingsStore.Account("", "Peugeot", "NO"), SettingsStore.Account("x", "Peugeot", "NO")))
        CarSources.store().add(car("VIN0000000000000A", "c1", "")); CarSources.store().add(car("VIN0000000000000B", "c2", "x"))
        app.settings.setNameFor("VIN0000000000000B", "Second")
        app.api.selectedVin = "VIN0000000000000A"
        app.settings.update { it.copy(carName = "First") }
        val vm = AppViewModel(app as Application)
        shadowOf(Looper.getMainLooper()).idle()
        vm.switchTo("x", "VIN0000000000000B")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Second", app.settings.value.carName)
        assertEquals("First", app.settings.nameFor("VIN0000000000000A"))
    }

    @Test fun campModeStaysSilentWhilePausedForABluetoothCar() {
        signIn("", "c1")
        app.secure.put(RemoteControl.K_OTP, "{}")
        CarSources.store().add(car("VIN0000000000000A", "c1", ""))
        app.api.selectedVin = "VIN0000000000000A"
        androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        app.settings.setRaw("campOn", "1")
        app.settings.setRaw("campRemind", "0")
        assertNull(kotlinx.coroutines.runBlocking { CampMode.tick(app) })
        assertEquals("still on", true, CampMode.isOn(app))
    }

    @Test fun oneFailedLookupDuringASwitchDoesNotDropTheAccount() {
        for (first in 1..12) {
            app.secure.profile = ""
            signIn("", "c1"); signIn("a2", "c2")
            app.settings.saveAccounts(listOf(SettingsStore.Account("", "peugeot", "NO"), SettingsStore.Account("a2", "opel", "DE")))
            app.settings.activeAccount = ""
            CarSources.store().add(car("VIN0000000000000A", "c1", "")); CarSources.store().add(car("VIN0000000000000B", "c2", "a2"))
            val vm = AppViewModel(app as Application)
            shadowOf(Looper.getMainLooper()).idle()
            var n = 0
            lookupFails = { ++n == first }
            try { vm.switchTo("a2", "VIN0000000000000B") } finally { lookupFails = { false } }
            shadowOf(Looper.getMainLooper()).idle()
            org.junit.Assert.assertTrue("lookup $first", app.settings.accounts().any { it.id == "" })
        }
    }
}

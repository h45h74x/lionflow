package no.lionflow.app.api

import android.app.Application
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import no.lionflow.app.LionFlowApp
import no.lionflow.app.model.ChargePower
import no.lionflow.app.model.Program
import no.lionflow.app.work.SmartSchedule
import no.lionflow.app.model.VehicleStatus
import no.lionflow.app.ui.AppViewModel
import no.lionflow.app.ui.UiState
import no.lionflow.app.work.ChargeLimit
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import kotlinx.coroutines.runBlocking
import no.lionflow.app.data.SecureStore
import no.lionflow.app.data.SettingsStore
import org.eclipse.paho.client.mqttv3.MqttCallback
import org.eclipse.paho.client.mqttv3.MqttClient
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStore
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.Security
import java.security.cert.Certificate
import java.time.Duration
import java.util.Collections
import java.util.Date
import javax.crypto.spec.SecretKeySpec

/** The test computer has no Android key store: one fixed key stands in for it, so [SecureStore] works. */
class FakeKeyStore : KeyStoreSpi() {
    override fun engineGetEntry(alias: String?, p: KeyStore.ProtectionParameter?): KeyStore.Entry =
        KeyStore.SecretKeyEntry(SecretKeySpec(ByteArray(32), "AES"))
    override fun engineLoad(stream: InputStream?, password: CharArray?) {}
    override fun engineStore(stream: OutputStream?, password: CharArray?) {}
    override fun engineGetKey(alias: String?, password: CharArray?): Key = SecretKeySpec(ByteArray(32), "AES")
    override fun engineGetCertificateChain(alias: String?): Array<Certificate>? = null
    override fun engineGetCertificate(alias: String?): Certificate? = null
    override fun engineGetCreationDate(alias: String?): Date? = null
    override fun engineSetKeyEntry(alias: String?, key: Key?, password: CharArray?, chain: Array<out Certificate>?) {}
    override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<out Certificate>?) {}
    override fun engineSetCertificateEntry(alias: String?, cert: Certificate?) {}
    override fun engineDeleteEntry(alias: String?) {}
    override fun engineAliases() = Collections.enumeration(emptyList<String>())
    override fun engineContainsAlias(alias: String?) = true
    override fun engineSize() = 1
    override fun engineIsKeyEntry(alias: String?) = true
    override fun engineIsCertificateEntry(alias: String?) = false
    override fun engineGetCertificateAlias(cert: Certificate?): String? = null
}

/** A command goes to the car and account that were selected when it was asked for, however long it then waits. */
@RunWith(RobolectricTestRunner::class)
// The app brings Conscrypt for Android (old phones), which has no library for the test computer.
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [34], application = CommandKeepsItsCarTest.TestApp::class)
class CommandKeepsItsCarTest {
    /** The app with only what a command needs: no sign-in, no background work. */
    class TestApp : LionFlowApp() {
        override fun onCreate() {}
    }

    companion object {
        @BeforeClass @JvmStatic fun keyStore() {
            Security.addProvider(object : Provider("AndroidKeyStore", 1.0, "for tests") {
                init { put("KeyStore.AndroidKeyStore", FakeKeyStore::class.java.name) }
            })
        }
    }

    /** Stands in for Peugeot's server: keeps what is published and lets a test answer it. */
    internal class Server : MqttClient("tcp://localhost:1", "test", MemoryPersistence()) {
        val published = mutableListOf<Pair<String, JSONObject>>()
        var onConnect: () -> Unit = {}
        /** The return code for the request number (from 1). */
        var answer: (Int) -> String = { "0" }
        /** The car's own reason, sent with each answer. */
        var respData: JSONObject? = null
        private var callback: MqttCallback? = null
        private var up = false
        override fun setCallback(callback: MqttCallback?) { this.callback = callback }
        override fun connect(options: MqttConnectOptions?) { up = true; onConnect() }
        override fun isConnected() = up
        override fun subscribe(topicFilter: String?, qos: Int) {}
        override fun disconnect(quiesceTimeout: Long) { up = false }
        override fun close() {}
        override fun publish(topic: String, message: MqttMessage) {
            val j = JSONObject(String(message.payload))
            published += topic to j
            reply(answer(published.size))
        }
        /** An answer about the last request. */
        fun reply(code: String) {
            val j = JSONObject().put("correlation_id", published.last().second.getString("correlation_id")).put("return_code", code)
            respData?.let { j.put("resp_data", it) }
            callback!!.messageArrived("reply", MqttMessage(j.toString().toByteArray()))
        }
    }

    private lateinit var app: TestApp
    private lateinit var secure: SecureStore
    private lateinit var api: StellantisApi
    private lateinit var remote: RemoteControl
    private val server = Server()

    private fun car(vin: String) = Vehicle(id = vin, vin = vin, motorization = "Electric", brand = "Peugeot", pictureUrl = null, maintenanceHref = null)

    private fun account(profile: String, customer: String, vararg vins: String) {
        secure.put(StellantisApi.K_CUSTOMER, customer, profile)
        secure.put(StellantisApi.K_VEHICLES, JSONArray(vins.map { car(it).toJson() }).toString(), profile)
        secure.put("mqtt_access", "token-$customer", profile)
        secure.put("mqtt_expires", (System.currentTimeMillis() + 3_600_000).toString(), profile)
        secure.put("otp_state", "{}", profile)
    }

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication() as TestApp
        secure = SecureStore(app)
        app.secure = secure
        app.settings = SettingsStore(app)
        api = StellantisApi(app, secure, app.settings)
        app.api = api
        account("", "cid1", "VIN-A", "VIN-B")
        account("other", "cid2", "VIN-C")
        api.selectedVin = "VIN-A"
        remote = RemoteControl(api, secure)
        remote.newClient = { server }
        app.remote = remote
    }

    private fun vins() = server.published.map { it.second.getString("vin") }

    @Test fun withoutASwitchTheMessageIsAsBefore() = runBlocking {
        assertEquals(CommandResult.Success, remote.lock(false))
        val (topic, j) = server.published.single()
        assertEquals("psa/RemoteServices/from/cid/cid1/Doors", topic)
        assertEquals("VIN-A", j.getString("vin"))
        assertEquals("cid1", j.getString("customer_id"))
        assertEquals("token-cid1", j.getString("access_token"))
        assertEquals("unlock", j.getJSONObject("req_parameters").getString("action"))
    }

    @Test fun switchingCarWhileTheCommandWaitsKeepsTheCar() = runBlocking {
        server.onConnect = { api.selectedVin = "VIN-B" }
        assertEquals(CommandResult.Success, remote.lock(false))
        assertEquals(listOf("VIN-A"), vins())
    }

    @Test fun switchingCarBeforeARetryKeepsTheCar() = runBlocking {
        server.answer = { n -> if (n == 1) { api.selectedVin = "VIN-B"; "300" } else "0" }
        assertEquals(CommandResult.Success, remote.lock(false))
        assertEquals(listOf("VIN-A", "VIN-A"), vins())
    }

    @Test fun switchingAccountSendsNothingAndFails() = runBlocking {
        server.onConnect = { api.switchProfile("other") }
        val r = remote.lock(false)
        assertTrue(r.toString(), r is CommandResult.Failed)
        assertEquals(emptyList<String>(), vins())
    }

    @Test fun switchingAccountBeforeARetrySendsNothingMore() = runBlocking {
        server.answer = { api.switchProfile("other"); "300" }
        val r = remote.lock(false)
        assertTrue(r.toString(), r is CommandResult.Failed)
        assertEquals(listOf("VIN-A"), vins())
    }

    @Test fun aRefusedCommandIsNotedForItsOwnCar() = runBlocking {
        server.answer = { api.selectedVin = "VIN-B"; "not_compatible" }
        remote.horn()
        assertEquals(setOf("VIN-A|/Horn"), remote.unsupported.value)
    }

    // ---------------- after "start" and "stop" pre-heating ----------------

    private var asked = 0

    /** No waiting, and the car says whether it pre-heats; [meanwhile] happens while it is asked. */
    private fun followUp(on: Boolean, meanwhile: () -> Unit = {}) {
        remote.pause = {}
        remote.carStatus = { v ->
            asked++
            meanwhile()
            val ac = JSONObject().put("status", if (on) "Enabled" else "Disabled")
            api.parseStatus(v, JSONObject().put("preconditioning", JSONObject().put("airConditioning", ac))
                .put("updatedAt", "2099-01-01T00:00:00Z"))
        }
    }

    @Test fun theStopCheckAfterASwitchSendsNothing() = runBlocking {
        followUp(on = true)
        val car = remote.target()
        api.selectedVin = "VIN-B"
        assertTrue(remote.confirmPreconditioningStopped(car, 0L) { JSONObject() })
        assertEquals(emptyList<String>(), vins())
        assertEquals(0, asked)
    }

    @Test fun switchingWhileTheStopCheckReadsSendsNothing() = runBlocking {
        followUp(on = true) { api.selectedVin = "VIN-B" }
        assertTrue(remote.confirmPreconditioningStopped(remote.target(), 0L) { JSONObject() })
        assertEquals(emptyList<String>(), vins())
    }

    @Test fun aSecondStopIsSent() = runBlocking {
        followUp(on = true)
        remote.confirmPreconditioningStopped(remote.target(), 0L) { JSONObject() }
        assertEquals(listOf("VIN-A"), vins())
    }

    @Test fun theStartCheckAfterASwitchSaysNothing() = runBlocking {
        followUp(on = false)
        val car = remote.target()
        api.selectedVin = "VIN-B"
        assertNull(remote.confirmPreconditioningStarted(car, 0L))
        assertEquals(0, asked)
    }

    @Test fun switchingWhileTheStartCheckReadsSaysNothing() = runBlocking {
        followUp(on = false) { api.selectedVin = "VIN-B" }
        assertNull(remote.confirmPreconditioningStarted(remote.target(), 0L))
    }

    @Test fun theSecondStopIsNotSentWithAnotherCarsSchedules() = runBlocking {
        followUp(on = true)
        // The schedules come from the screen, which shows the other car by then.
        assertTrue(remote.confirmPreconditioningStopped(remote.target(), 0L) { api.selectedVin = "VIN-B"; JSONObject() })
        assertEquals(emptyList<String>(), vins())
    }

    // ---------------- what the screen shows of a command's result ----------------

    private fun status(vin: String, charging: JSONObject = JSONObject()): VehicleStatus = api.parseStatus(car(vin),
        JSONObject().put("energies", JSONArray().put(JSONObject().put("type", "Electric").put("level", 50)
            .put("extension", JSONObject().put("electric", JSONObject().put("charging", charging))))))

    private fun screenModel(): AppViewModel {
        secure.put(StellantisApi.K_REFRESH, "refresh")
        secure.put("security_code", "1234")     // locked: nothing is fetched at start
        app.settings.update { it.copy(appLock = true) }
        return AppViewModel(app).also { show(it, "VIN-A") }
    }

    private fun field(name: String) = AppViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }

    @Suppress("UNCHECKED_CAST")
    private fun screen(vm: AppViewModel) = field("_ui").get(vm) as MutableStateFlow<UiState>

    private fun holdLock(vm: AppViewModel) = field("holdLock").get(vm)

    /** The app as it looks with [vin] picked: unlocked, not pre-heating. */
    private fun show(vm: AppViewModel, vin: String) {
        api.selectedVin = vin
        screen(vm).update { it.copy(vehicle = car(vin), status = status(vin).copy(locked = false, preconditioningOn = false)) }
    }

    private fun finish(vm: AppViewModel) {
        val end = System.currentTimeMillis() + 30_000
        while (vm.ui.value.commandInProgress != null && System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))     // the car's answer is waited for by the clock
            Thread.sleep(5)
        }
        assertNull(vm.ui.value.commandInProgress)
    }

    @Test fun aResultIsShownOnItsCar() {
        val vm = screenModel()
        vm.lockCar(true)
        finish(vm)
        assertEquals(true, vm.ui.value.status?.locked)
    }

    @Test fun aResultForAnotherCarIsNotShownOnThisOne() {
        val vm = screenModel()
        server.answer = { show(vm, "VIN-B"); "0" }
        vm.lockCar(true)
        finish(vm)
        assertEquals(listOf("VIN-A"), vins())
        assertEquals(false, vm.ui.value.status?.locked)
        assertNull(holdLock(vm))
    }

    private val otherHold = no.lionflow.app.model.LockHold(false, 1L)

    @Test fun aFailureForAnotherCarLeavesThisCarsHold() {
        val vm = screenModel()
        server.answer = { show(vm, "VIN-B"); field("holdLock").set(vm, otherHold); "422" }
        vm.lockCar(true)
        finish(vm)
        assertNotNull(holdLock(vm))
    }

    @Test fun aLateFailureForAnotherCarLeavesThisCarsHold() {
        val vm = screenModel()
        server.answer = { show(vm, "VIN-B"); "903" }
        vm.lockCar(true)
        finish(vm)
        field("holdLock").set(vm, otherHold)
        server.reply("422")
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(holdLock(vm))
    }

    @Test fun alreadyPreheatingIsNotShownOnAnotherCar() {
        val vm = screenModel()
        server.respData = JSONObject().put("error", 1)
        server.answer = { show(vm, "VIN-B"); "422" }
        vm.preconditioning(true)
        finish(vm)
        assertFalse(vm.ui.value.status!!.preconditioningOn)
    }

    @Test fun aLateFailureClearsItsCarsHold() {
        val vm = screenModel()
        server.answer = { "903" }
        vm.lockCar(true)
        finish(vm)
        assertNotNull(holdLock(vm))
        server.reply("422")
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(holdLock(vm))
    }

    @Test fun alreadyPreheatingIsShownAsOn() {
        val vm = screenModel()
        server.respData = JSONObject().put("error", 1)
        server.answer = { "422" }
        vm.preconditioning(true)
        finish(vm)
        assertTrue(vm.ui.value.status!!.preconditioningOn)
    }

    @Test fun schedulesSavedForAnotherCarAreNotRecordedForThisOne() {
        val vm = screenModel()
        ChargePower.init(app, app.settings, "VIN-A")
        app.settings.update { it.copy(smartMode = "cold") }
        server.answer = { show(vm, "VIN-B"); "0" }
        vm.savePrograms(listOf(Program(1, listOf("Mon"), 7, 0, true)))
        finish(vm)
        assertEquals(listOf("VIN-A"), vins())
        assertEquals("", app.settings.pendingPrograms)
        assertNull(SmartSchedule.desired(app))
    }

    // ---------------- the widget, watch or Android Auto switched the car while the app stayed open ----------------

    private val tapAgain = "The car was switched. Tap again."

    @Test fun aTapAfterASwitchElsewhereSendsNothingAndShowsThatCar() {
        val vm = screenModel()
        api.selectedVin = "VIN-B"     // as Garage.activate does
        vm.lockCar(true)
        finish(vm)
        assertEquals(emptyList<String>(), vins())
        assertEquals("VIN-B", vm.ui.value.vehicle?.vin)
        assertEquals(tapAgain, vm.ui.value.message)
        vm.lockCar(true)
        finish(vm)
        assertEquals(listOf("VIN-B"), vins())
    }

    @Test fun aTapAfterASwitchToAnotherAccountSendsNothing() {
        val vm = screenModel()
        secure.put(StellantisApi.K_REFRESH, "refresh", "other")
        secure.put("security_code", "1234", "other")
        api.switchProfile("other")
        vm.lockCar(true)
        finish(vm)
        assertEquals(emptyList<String>(), vins())
        assertEquals("VIN-C", vm.ui.value.vehicle?.vin)
        assertEquals(tapAgain, vm.ui.value.message)
    }

    @Test fun theOtherTapsThatReachTheCarSendNothingAfterASwitch() {
        val vm = screenModel()
        val before = app.settings.value
        val taps = listOf<Pair<String, () -> Unit>>(
            "charging times" to { vm.setChargeWindow(true, 60, 120) },
            "second time" to { vm.setChargeWindow2(true, 180, 240) },
            "days" to { vm.setChargeWindowDays(false, 31) },
            "smart schedule" to { vm.setSmart("below") },
            "refresh" to { vm.refreshNow() },
        )
        for ((name, tap) in taps) {
            show(vm, "VIN-A")
            vm.clearMessage()
            api.selectedVin = "VIN-B"
            tap()
            assertEquals(name, tapAgain, vm.ui.value.message)
            assertEquals(name, "VIN-B", vm.ui.value.vehicle?.vin)
        }
        assertEquals(before, app.settings.value)
        assertEquals(emptyList<String>(), vins())
    }

    @Test fun noWakeUpForAnotherCarBeforeTheTapIsConfirmed() {
        val vm = screenModel()
        api.selectedVin = "VIN-B"
        vm.prewakeForAction()
        repeat(40) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5) }
        assertEquals(emptyList<String>(), vins())
        assertEquals("VIN-A", vm.ui.value.vehicle?.vin)     // the screen changes at the tap itself
    }

    @Test fun aConfirmationLeftOpenForAnotherCarSendsNothing() {
        val vm = screenModel()
        val confirmed = vm.forShownCar { vm.lockCar(true) }
        api.selectedVin = "VIN-B"
        vm.onForeground()     // the screen shows B while the question for A is still open
        confirmed()
        finish(vm)
        assertEquals(emptyList<String>(), vins())
        assertEquals(tapAgain, vm.ui.value.message)
    }

    @Test fun aConfirmationForTheCarStillShownIsSent() {
        val vm = screenModel()
        val confirmed = vm.forShownCar { vm.lockCar(true) }
        vm.onForeground()
        confirmed()
        finish(vm)
        assertEquals(listOf("VIN-A"), vins())
    }

    @Test fun aConfirmedActionLooksAtTheStoredCarToo() {
        val vm = screenModel()
        var ran = 0
        api.selectedVin = "VIN-B"     // no onForeground: camp mode would reach B from A's screen
        vm.forShownCar { ran++ }()
        assertEquals(0, ran)
        assertEquals(tapAgain, vm.ui.value.message)
        assertEquals("VIN-B", vm.ui.value.vehicle?.vin)
    }

    private fun assertNothingWasSwitched(vm: AppViewModel) {
        var ran = 0
        vm.forShownCar { ran++ }()
        assertEquals(1, ran)
        vm.refreshNow()
        assertNotEquals(tapAgain, vm.ui.value.message)
    }

    @Test fun aCarNotOnScreenYetIsNotASwitch() {
        val vm = screenModel()
        screen(vm).update { it.copy(vehicle = null) }
        assertNothingWasSwitched(vm)
    }

    @Test fun anEmptyStoredListIsNotASwitch() {
        val vm = screenModel()
        secure.put(StellantisApi.K_VEHICLES, "[]")
        assertNothingWasSwitched(vm)
    }

    // ---------------- two commands for one decision of the charge limit ----------------

    private fun switchAfterTheFirstCommand() {
        app.settings.update { it.copy(chargeLimitOn = true, chargeLimitPct = 80, chargeForce = true, chargeWindowOn = false) }
        server.answer = { n -> if (n == 1) api.selectedVin = "VIN-B"; "0" }
    }

    private val ended = JSONObject().put("plugged", true).put("status", "Finished").put("type", "Partial")

    @Test fun chargingPastTheLimitStaysWithOneCar() = runBlocking {
        switchAfterTheFirstCommand()
        ChargeLimit.force(app, status("VIN-A", ended))
        assertEquals(listOf("VIN-A", "VIN-A"), vins())
    }

    @Test fun chargingOnAfterARecheckStaysWithOneCar() = runBlocking {
        switchAfterTheFirstCommand()
        app.settings.setRaw("chargeLimitStopped", "80.0,${System.currentTimeMillis()},0")
        ChargeLimit.recheck(app, status("VIN-A", ended))
        assertEquals(listOf("VIN-A", "VIN-A"), vins())
    }
}

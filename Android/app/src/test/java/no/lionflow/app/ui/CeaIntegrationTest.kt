package no.lionflow.app.ui

import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Intent
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.robolectric.Shadows.shadowOf
import no.lionflow.app.api.AuthExpiredException
import no.lionflow.app.api.StellantisApi
import no.lionflow.app.bluetooth.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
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

/** Nothing here reaches a network: every request is answered by the interceptor. */
@RunWith(RobolectricTestRunner::class)
@Config(application = SwitchTestApp::class, sdk = [34])
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
class CeaIntegrationTest {
    @org.junit.After fun realClient() { no.lionflow.app.api.Http.testClient = null }
    private val app get() = RuntimeEnvironment.getApplication() as SwitchTestApp
    private val requests = mutableListOf<Request>()
    private var refreshAnswer = 200 to """{"access_token":"access-new","refresh_token":"refresh-new","expires_in":3600}"""
    private val signed = Base64.getEncoder().encodeToString("""{"expires_in":604800}""".toByteArray())

    /** When set, the next request waits: [first] tells it has arrived, [second] lets it answer. */
    private var hold: Pair<CountDownLatch, CountDownLatch>? = null

    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val req = chain.request()
        hold?.let { (arrived, release) -> arrived.countDown(); release.await(5, TimeUnit.SECONDS) }
        requests += req
        val (code, body) = if ("virtualkey" in req.url.encodedPath) 200 to """{"token":"$signed","token_signature":"sig"}""" else refreshAnswer
        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("x")
            .body(body.toResponseBody("application/json".toMediaType())).build()
    }.build()

    private lateinit var api: StellantisApi
    // Owned by the second account, with a brand and country unlike the active account's.
    private val car = BtCar("TESTVIN0000000001", "c", BtEnergy.Petrol, "00:11:22:33:44:55", emptySet(), "cust-2", "2", "opel", "DE")

    @Before fun setUp() {
        BtSession.reset()
        CeaService.active = null; CeaService.starting = false
        app.settings.update { it.copy(brand = "peugeot", country = "NO") }
        app.secure.profile = ""
        app.secure.put(StellantisApi.K_REFRESH, "refresh-active")
        app.secure.put(StellantisApi.K_REFRESH, "refresh-old", "2")
        app.secure.put(StellantisApi.K_CUSTOMER, "cust-2", "2")
        no.lionflow.app.api.Http.testClient = http
        api = StellantisApi(app, app.secure, app.settings)
        CarSources.store().add(car)
    }

    private fun tokens() = CeaTokens(CarSources.store(), { c, data -> api.ceaToken(c.profileId, c.brand, c.country, data) }, { BtWiring.owns(api, it) })

    @Test fun theLogShowsRenewalAndTokenRequestWithoutSecrets() = runBlocking {
        val lines = mutableListOf<String>()
        CeaLog.reset()
        CeaLog.sink = { lines += it }
        CeaServer.serve(FakeListener(FakeCar()), car, "test.app", onTrip = { false }, backup = {}) { data, rejected -> tokens().tokenFor(car, data, rejected) }
        val all = lines.joinToString("\n")
        listOf("sign-in: renewing", "sign-in renewal: HTTP success", "token request: HTTP success").forEach { assertTrue(all, all.contains(it)) }
        listOf("access-new", "refresh-new", "refresh-old", "cust-2", car.vin, car.deviceAddress, signed).forEach { assertTrue(it, !all.contains(it)) }
    }

    @Test fun connectFetchesTheTokenForTheCarsAccountAndOpens() = runBlocking {
        val tokens = tokens()
        val states = mutableListOf<String?>()
        val fake = object : CeaLink by FakeCar() {
            override fun close() { states += BtSession.state.value.connectedVin }
        }
        var open: String? = null
        CeaServer.serve(FakeListener(fake), car, "test.app", onTrip = { false }, backup = {}) { data, rejected ->
            tokens.tokenFor(car, data, rejected).also { open = it?.getString("token_signature") }
        }
        assertEquals("sig", open)
        assertNull("disconnected after the car closed", BtSession.state.value.connectedVin)

        val (refresh, cea) = requests
        assertTrue(refresh.url.host.contains("opel"))
        assertEquals("refresh-old", refresh.url.queryParameter("refresh_token"))
        assertEquals("/connectedcar/v4/virtualkey/infotainment/token", cea.url.encodedPath)
        assertEquals("Bearer access-new", cea.header("Authorization"))
        assertEquals("clientsB2COpel", cea.header("x-introspect-realm"))
        assertNotNull(cea.header("client_secret"))
        val body = JSONObject(Buffer().also { cea.body!!.writeTo(it) }.readUtf8())
        assertEquals(1, body.getInt("version"))
        assertEquals("Q0FS", JSONObject(body.getString("vehicle")).getString("CarData"))

        assertEquals("refresh-new", app.secure.get(StellantisApi.K_REFRESH, "2"))
        assertEquals("the active account is untouched", "refresh-active", app.secure.get(StellantisApi.K_REFRESH, ""))
        assertEquals("", app.secure.profile)
        val raw = app.getSharedPreferences(SecureBtStorage.FILE, 0).all.values.joinToString()
        assertTrue("stored encrypted", raw.isNotEmpty() && signed !in raw && "sig\"" !in raw)
        assertNotNull(CarSources.store().token(car.vin))

        app.secure.profile = "2"
        api.signOut()
        assertNull(CarSources.store().token(car.vin))
    }

    private val backedUp = mutableListOf<JSONObject>()

    private suspend fun drive(fake: FakeCar, backup: (JSONObject) -> Unit = { backedUp += it }) {
        val tokens = tokens()
        CeaServer.serve(FakeListener(fake), car, "test.app", onTrip = { BtWiring.saveTrip(api, car, it) }, backup = backup) { data, rejected ->
            tokens.tokenFor(car, data, rejected)
        }
    }

    @Test fun theStoredTripReachesTheStoreAndIsCountedOnce() = runBlocking {
        val lines = mutableListOf<String>()
        CeaLog.reset()
        CeaLog.sink = { lines += it }
        val cars = List(2) { FakeCar(tripCount = 1, storedTrip = FakeCar.trip()) }
        cars.forEach { drive(it) }
        assertEquals("each read trip is backed up before its ack", 2, backedUp.size)
        cars.forEach { assertEquals("each trip is acked once", listOf<Any?>(7), it.acked.toList()) }
        val snap = CarSources.store().snapshot(car.vin)!!
        assertEquals(1, org.json.JSONArray(snap.tripsJson).length())
        assertEquals(12343.3, JSONObject(snap.statusJson!!).getJSONObject("odometer").getDouble("mileage"), 0.0)
        assertEquals(1, BtSession.state.value.importedCount(car.vin))
        val all = lines.joinToString("\n")
        listOf("12343", "59.1234", "10.1234", car.vin, "2026-01-02").forEach { assertTrue(it, it !in all) }
    }

    /** Two trips in the car; [gone] happens after the first one, while the second is being saved. */
    private fun losesTheCarBetweenTwoTrips(gone: () -> Unit) = runBlocking {
        val fake = FakeCar(stored = listOf(FakeCar.trip(1), FakeCar.trip(2)))
        drive(fake) { backedUp += it; if (backedUp.size == 2) gone() }
        assertEquals(2, backedUp.size)
        assertEquals("the second trip stays in the car", listOf<Any?>(1), fake.acked.toList())
    }

    @Test fun noAckForATripAfterSignOutMidSync() = losesTheCarBetweenTwoTrips { api.forgetSignIn("2") }

    @Test fun noAckForATripAfterTheCarIsRemovedMidSync() = losesTheCarBetweenTwoTrips { CarSources.store().remove(car.vin) }

    private fun unusable() = JSONObject().put("CEA.SmartApps.TripNumber", 9)

    @Test fun anUnusableTripWithARawCopyIsAcked() = runBlocking {
        val fake = FakeCar(stored = listOf(unusable()))
        drive(fake)
        assertEquals(1, backedUp.size)
        assertEquals(listOf<Any?>(9), fake.acked.toList())
    }

    @Test fun anUnusableTripWithoutARawCopyStaysInTheCar() = runBlocking {
        val fake = FakeCar(stored = listOf(unusable()))
        drive(fake) { error("no space") }
        assertTrue(fake.acked.isEmpty())
    }

    @Test fun anUnusableTripAfterSignOutStaysInTheCar() = runBlocking {
        val fake = FakeCar(stored = listOf(unusable()))
        drive(fake) { api.forgetSignIn("2") }
        assertTrue(fake.acked.isEmpty())
    }

    @Test fun nothingIsStoredForARemovedOrSignedOutCar() {
        CarSources.store().remove(car.vin)
        BtWiring.saveTrip(api, car, FakeCar.trip())
        assertNull(CarSources.store().snapshot(car.vin))
        CarSources.store().add(car)
        api.forgetSignIn("2")
        BtWiring.saveTrip(api, car, FakeCar.trip())
        assertNull(CarSources.store().snapshot(car.vin))
        assertEquals(0, BtSession.state.value.importedCount(car.vin))
    }

    @Test fun aWrongCarClockDoesNotFreezeTheStatus() {
        BtWiring.saveTrip(api, car, FakeCar.trip(1, "2099-01-02T17:14:42.000Z", "2099-01-02T17:24:42.000Z"))
        fun snap() = CarSources.store().snapshot(car.vin)!!
        assertEquals("the trip is kept", 1, org.json.JSONArray(snap().tripsJson).length())
        assertNull(snap().statusJson)
        assertEquals(0L, snap().syncedAtMillis)
        BtWiring.saveTrip(api, car, FakeCar.trip(2))
        assertNotNull(snap().statusJson)
    }

    @Test fun theServiceStoresTheTripTheCarSends() {
        app.api = api
        shadowOf(app as android.app.Application).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
        val fake = FakeCar(tripCount = 1, storedTrip = FakeCar.trip())
        val listener = FakeListener(fake)
        CeaService.listenerFactory = { listener }
        val controller = org.robolectric.Robolectric.buildService(CeaService::class.java).create()
        try {
            controller.get().onStartCommand(Intent().putExtra(CeaService.EXTRA_VIN, car.vin), 0, 1)
            val until = System.currentTimeMillis() + 10_000
            while (CarSources.store().snapshot(car.vin) == null && System.currentTimeMillis() < until) Thread.sleep(20)
            assertEquals(1, org.json.JSONArray(CarSources.store().snapshot(car.vin)!!.tripsJson).length())
        } finally {
            controller.destroy()
            fake.close()
            CeaService.listenerFactory = null
        }
    }

    @Test fun theOpenAppShowsANewTripAtOnce() {
        app.api = api
        app.remote = no.lionflow.app.api.RemoteControl(api, app.secure)
        CarSources.init(CarSources.store(), { api.selectedVin }, { "cust-2" }, { true }, { api.blankStatus(BtVehicles.toVehicle(it)) })
        CarSources.store().add(car.copy(features = BtFeature.values().toSet()))
        app.secure.profile = "2"
        api.selectedVin = car.vin
        val vm = AppViewModel(app)
        val main = shadowOf(android.os.Looper.getMainLooper())
        main.idle()
        assertEquals(car.vin, vm.ui.value.vehicle?.vin)
        assertEquals(0, vm.ui.value.trips.size)
        BtWiring.saveTrip(api, car, FakeCar.trip())
        settle(vm)
        assertEquals(1, vm.ui.value.trips.size)
        assertEquals(12343.3, vm.ui.value.status!!.odometerKm!!, 0.0)
        assertTrue("no server call", requests.isEmpty())
    }

    @Test fun theNotificationSaysConnectedOnlyWhileASessionIsOpen() {
        shadowOf(app as android.app.Application).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
        val gate = CountDownLatch(1)
        CeaService.listenerFactory = {
            object : CeaListener {
                override fun accept(): CeaLink { gate.await(); throw java.io.IOException("closed") }
                override fun close() = gate.countDown()
            }
        }
        try {
            val controller = org.robolectric.Robolectric.buildService(CeaService::class.java).create()
            val service = controller.get()
            service.onStartCommand(Intent().putExtra(CeaService.EXTRA_VIN, car.vin), 0, 1)
            val nm = shadowOf(app.getSystemService(NotificationManager::class.java))
            fun title(): String {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                return nm.allNotifications.single().extras.getString(android.app.Notification.EXTRA_TITLE)!!
            }
            assertEquals("Waiting for your car", title())
            BtSession.connected(car.vin)
            assertEquals("Connected to your car", title())
            BtSession.disconnected(car.vin)
            assertEquals("Waiting for your car", title())
            controller.destroy()
        } finally {
            CeaService.listenerFactory = null
        }
    }

    @Test fun deadRefreshTokenSignsOutOnlyThatAccount() {
        refreshAnswer = 400 to """{"error":"invalid_grant"}"""
        assertThrows(AuthExpiredException::class.java) { runBlocking { api.renewProfile("2", car.brand, car.country) } }
        assertNull(app.secure.get(StellantisApi.K_REFRESH, "2"))
        assertEquals("refresh-active", app.secure.get(StellantisApi.K_REFRESH, ""))
    }

    /** Runs [during] while a renewal is waiting for the server's answer. */
    private fun whileRenewing(during: (Job) -> Unit) = runBlocking {
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        hold = arrived to release
        val job = launch(Dispatchers.IO) { runCatching { api.renewProfile("2", car.brand, car.country) } }
        assertTrue(arrived.await(5, TimeUnit.SECONDS))
        during(job)
        release.countDown()
        job.join()
    }

    @Test fun cancelledRenewalStillStoresTheNewRefreshToken() {
        whileRenewing { it.cancel() }
        assertEquals("refresh-new", app.secure.get(StellantisApi.K_REFRESH, "2"))
    }

    @Test fun signOutDuringARenewalStaysSignedOut() {
        whileRenewing { app.secure.profile = "2"; api.signOut() }
        assertNull(app.secure.get(StellantisApi.K_REFRESH, "2"))
        assertNull(app.secure.get(StellantisApi.K_ACCESS, "2"))
    }

    @Test fun deadSignInFoundAtConnectAsksToSignIn() = runBlocking {
        refreshAnswer = 400 to """{"error":"invalid_grant"}"""
        app.api = api
        assertNull(BtWiring.tokens(app).tokenFor(car, "data", false))
        assertEquals(1, shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications.size)
    }

    private fun bluetooth(action: String) = CeaReceiver().onReceive(app, Intent(action)
        .putExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothAdapter.getDefaultAdapter().getRemoteDevice(car.deviceAddress)))

    @Test fun disconnectStopsTheLinkAlsoAfterSignOut() {
        app.api = api
        CeaService.active = car
        api.forgetSignIn("2")
        bluetooth(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(11, java.util.concurrent.TimeUnit.SECONDS) // the disconnect grace
        assertNotNull(shadowOf(app).nextStoppedService)
    }

    @Test fun signOutStopsOnlyThatAccountsLink() {
        CeaService.active = car
        app.secure.profile = ""
        api.signOut()
        assertNull(shadowOf(app).nextStoppedService)
        app.secure.profile = "2"
        api.signOut()
        assertNotNull(shadowOf(app).nextStoppedService)
        CeaService.active = null
    }

    @Test fun serverErrorKeepsTheSignIn() {
        refreshAnswer = 503 to "busy"
        assertThrows(Exception::class.java) { runBlocking { api.renewProfile("2", car.brand, car.country) } }
        assertEquals("refresh-old", app.secure.get(StellantisApi.K_REFRESH, "2"))
    }
}

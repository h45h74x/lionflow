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
        api = StellantisApi(app, app.secure, app.settings, http)
        CarSources.store().add(car)
    }

    private fun tokens() = CeaTokens(CarSources.store(), { c, data -> api.ceaToken(c.profileId, c.brand, c.country, data) }, { BtWiring.owns(api, it) })

    @Test fun theLogShowsRenewalAndTokenRequestWithoutSecrets() = runBlocking {
        val lines = mutableListOf<String>()
        CeaLog.reset()
        CeaLog.sink = { lines += it }
        CeaServer.serve(FakeListener(FakeCar()), car, "test.app") { data, rejected -> tokens().tokenFor(car, data, rejected) }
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
        CeaServer.serve(FakeListener(fake), car, "test.app") { data, rejected ->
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

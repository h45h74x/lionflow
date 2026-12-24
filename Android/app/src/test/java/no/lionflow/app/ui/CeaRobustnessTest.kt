package no.lionflow.app.ui

import android.app.NotificationManager
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import java.io.*
import java.util.Base64
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.lionflow.app.api.StellantisApi
import no.lionflow.app.api.StellantisConfig
import no.lionflow.app.model.Brand
import no.lionflow.app.bluetooth.*
import no.lionflow.app.data.SettingsStore
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = SwitchTestApp::class, sdk = [34])
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
/** Edge cases of the car link. Nothing reaches a network: every request is answered by the interceptor. */
class CeaRobustnessTest {
    @org.junit.After fun realClient() { no.lionflow.app.api.Http.testClient = null }
    private val app get() = RuntimeEnvironment.getApplication() as SwitchTestApp
    private val paths = mutableListOf<String>()
    private val auths = mutableListOf<String>()
    private var refresh = 200 to """{"access_token":"an","refresh_token":"rn","expires_in":3600}"""
    private var cea = mutableListOf<Pair<Int, String>>()
    private var onRefresh: () -> Unit = {}
    private val signed = Base64.getEncoder().encodeToString("""{"expires_in":604800}""".toByteArray())
    private val good = 200 to """{"token":"$signed","token_signature":"sig"}"""
    private val day = 86_400_000L

    private val http = OkHttpClient.Builder().addInterceptor { c ->
        val r = c.request(); paths += r.url.encodedPath; auths += r.header("Authorization").orEmpty()
        val (code, body) = if ("virtualkey" in r.url.encodedPath) (cea.removeFirstOrNull() ?: good) else { onRefresh(); refresh }
        Response.Builder().request(r).protocol(Protocol.HTTP_1_1).code(code).message("x")
            .body(body.toResponseBody("application/json".toMediaType())).build()
    }.build()

    private lateinit var api: StellantisApi
    private fun car(vin: String, mac: String, prof: String, cust: String) =
        BtCar(vin, "c", BtEnergy.Petrol, mac, emptySet(), cust, prof, "peugeot", "NO")
    private val a = car("TESTVINA000000001", "00:11:22:33:44:55", "", "cust-1")
    private val b = car("TESTVINB000000001", "00:11:22:33:44:66", "2", "cust-2")

    @Before fun setUp() {
        BtSession.reset()
        CeaService.active = null; CeaService.starting = false
        app.settings.update { it.copy(brand = "peugeot", country = "NO") }
        app.secure.profile = ""
        for ((p, c) in listOf("" to "cust-1", "2" to "cust-2")) {
            app.secure.put(StellantisApi.K_REFRESH, "r$p", p); app.secure.put(StellantisApi.K_CUSTOMER, c, p)
        }
        no.lionflow.app.api.Http.testClient = http
        api = StellantisApi(app, app.secure, app.settings)
        app.api = api
        CarSources.store().add(a); CarSources.store().add(b)
    }

    private fun tokens(now: () -> Long = System::currentTimeMillis) = CeaTokens(CarSources.store(),
        { c, d -> api.ceaToken(c.profileId, c.brand, c.country, d) }, { BtWiring.owns(api, it) },
        { c, e -> BtSession.problem(c.vin, CeaService.problemText(e)) }, now)

    private fun acl(action: String, mac: String) {
        val dev = app.getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice(mac)
        CeaReceiver().onReceive(app, Intent(action).putExtra(BluetoothDevice.EXTRA_DEVICE, dev))
    }
    private fun graceOver() { shadowOf(android.os.Looper.getMainLooper()).idleFor(11, java.util.concurrent.TimeUnit.SECONDS) }
    private fun stopped() = shadowOf(app as android.app.Application).nextStoppedService

    private val context get() = app as android.app.Application

    @Test fun anotherCarLeavingKeepsTheLink() {
        CeaService.active = a
        acl(BluetoothDevice.ACTION_ACL_DISCONNECTED, b.deviceAddress)
        graceOver()
        assertNull(stopped())
        acl(BluetoothDevice.ACTION_ACL_DISCONNECTED, a.deviceAddress)
        assertNull("the service waits out the grace", stopped())
        graceOver()
        assertNotNull(stopped())
    }

    @Test fun linkStopsAfterRemovalOfTheCar() {
        CeaService.active = a
        CarSources.store().remove(a.vin)
        acl(BluetoothDevice.ACTION_ACL_DISCONNECTED, a.deviceAddress)
        graceOver()
        assertNotNull(stopped())
    }

    @Test fun theSecondCarReplacesTheFirstOne() {
        shadowOf(context).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
        val closed = mutableListOf<Int>()
        var opened = 0
        CeaService.listenerFactory = {
            val n = ++opened
            val gate = java.util.concurrent.CountDownLatch(1)
            object : CeaListener {
                override fun accept(): CeaLink { gate.await(); throw IOException("closed") }
                override fun close() { closed += n; gate.countDown() }
            }
        }
        try {
            val service = org.robolectric.Robolectric.buildService(CeaService::class.java).create()
            fun start(car: BtCar) = service.get().onStartCommand(Intent().putExtra(CeaService.EXTRA_VIN, car.vin), 0, 1)
            start(a); start(a)
            assertEquals(1, opened)
            start(b)
            assertEquals(2, opened)
            assertEquals(listOf(1), closed)
            assertEquals(b, CeaService.active)
            service.destroy()
            assertNull(CeaService.active)
        } finally {
            CeaService.listenerFactory = null
        }
    }

    @Test fun removedCarMakesNoRequest() = runBlocking {
        val t = tokens(); CarSources.store().remove(a.vin)
        assertNull(t.tokenFor(a, "{}", false))
        assertEquals(emptyList<String>(), paths)
    }

    @Test fun sameCustomerUnderANewProfileIdConnects() = runBlocking {
        api.signOut()
        app.settings.saveAccounts(listOf(SettingsStore.Account("a3", "peugeot", "NO")))
        app.secure.put(StellantisApi.K_REFRESH, "r", "a3"); app.secure.put(StellantisApi.K_CUSTOMER, "cust-1", "a3")
        assertTrue(BtWiring.owns(api, a))
        assertNotNull(BtWiring.tokens(app).tokenFor(a, "{}", false))
    }

    /** Norway and Brazil have different client ids; the car was added in Norway. */
    @Test fun renewalUsesTheChosenAccountsCountryNotTheCars() = runBlocking {
        fun id(country: String) = StellantisConfig.load(app, Brand.PEUGEOT, country).basicToken
        assertNotEquals(id("NO"), id("BR"))
        // Not the active account: from the account list.
        app.settings.saveAccounts(listOf(SettingsStore.Account("", "peugeot", "NO"), SettingsStore.Account("2", "peugeot", "BR")))
        api.renewProfile("2", "peugeot", "NO")
        assertEquals("Basic ${id("BR")}", auths.last())
        // The active account: from the current settings.
        app.settings.activeAccount = "2"
        app.settings.update { it.copy(country = "BR") }
        app.settings.saveAccounts(emptyList())
        api.renewProfile("2", "peugeot", "NO")
        assertEquals("Basic ${id("BR")}", auths.last())
        // Unknown account: the car's values.
        api.renewProfile("", "peugeot", "NO")
        assertEquals("Basic ${id("NO")}", auths.last())
    }

    @Test fun rememberMeOffStillRenewsTheActiveAccountAtConnect() = runBlocking {
        app.settings.update { it.copy(rememberMe = false) }
        app.secure.put(StellantisApi.K_ACCESS, "old", ""); app.secure.put(StellantisApi.K_EXPIRES, "1", "")
        assertNotNull(tokens().tokenFor(a, "{}", false))
    }

    @Test fun leavingBeforeTheServiceIsInTheForegroundStopsItOnlyAfterwards() {
        shadowOf(context).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
        CeaService.listenerFactory = { error("no link for a car that already left") }
        try {
            acl(BluetoothDevice.ACTION_ACL_CONNECTED, a.deviceAddress)
            acl(BluetoothDevice.ACTION_ACL_DISCONNECTED, a.deviceAddress)
            assertNull("stopping now would crash the app", stopped())
            val service = org.robolectric.Robolectric.buildService(CeaService::class.java).create().get()
            service.onStartCommand(Intent().putExtra(CeaService.EXTRA_VIN, a.vin), 0, 1)
            assertNotNull(shadowOf(service).lastForegroundNotification)
            assertTrue(shadowOf(service).isStoppedBySelf)
        } finally {
            CeaService.listenerFactory = null
        }
    }

    @Test fun rememberMeOffRenewsNoSignInAtConnect() = runBlocking {
        app.settings.update { it.copy(rememberMe = false) }
        assertNull(tokens().tokenFor(b, "{}", false))
        assertEquals(emptyList<String>(), paths)
        assertNotNull(app.secure.get(StellantisApi.K_REFRESH, "2"))
    }

    @Test fun deeplyNestedMessageEndsTheSession() = runBlocking {
        var crashed: Throwable? = null
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> crashed = e }
        try {
            val l = Raw(CeaFrame.encode("{\"a\":" + "[".repeat(65_000)))
            withTimeout(60_000) { CeaServer.serve(FakeListener(l), a, "app", onTrip = { false }, backup = {}) { _, _ -> error("no token may be asked") } }
            assertTrue(l.closed)
            assertNull(crashed)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
    }

    // ---- behaviour that should hold ----

    @Test fun ok_renewalBoundaryAndExpiry() = runBlocking {
        var now = 1_000L; val t = tokens { now }
        assertNotNull(t.tokenFor(a, "{}", false)); val calls = paths.size
        now += 3 * day; t.tokenFor(a, "{}", false); assertTrue("exactly 4 days left renews", paths.size > calls)
        cea = mutableListOf(503 to "x", 503 to "x", 503 to "x")
        now += 7 * day - 1; assertNotNull(t.tokenFor(a, "{}", false))
        now += CeaTokens.RETRY_AFTER_MS; assertNull(t.tokenFor(a, "{}", false))
    }

    @Test fun ok_401RenewsOnceAnd403KeepsSignIn() = runBlocking {
        cea = mutableListOf(401 to "no", good)
        assertNotNull(tokens().tokenFor(a, "{}", false)); assertEquals(4, paths.size)
        paths.clear(); cea = mutableListOf(403 to "no")
        assertNull(tokens().tokenFor(b, "{}", false)); assertNotNull(app.secure.get(StellantisApi.K_REFRESH, "2"))
        assertEquals("The car token couldn't be fetched (error 403)", BtSession.state.value.problems[b.vin])
    }

    @Test fun ok_garbageTokenAnswersStoreNothing() = runBlocking {
        for (body in listOf("", "[]", "<html>", "{}", """{"token":"!!","token_signature":"s"}""", """{"token":"e30=","token_signature":"s"}""")) {
            cea = mutableListOf(200 to body)
            assertNull(body, tokens().tokenFor(a, "{}", false)); assertNull(CarSources.store().token(a.vin))
        }
    }

    private class Raw(bytes: ByteArray, override val address: String = "00:11:22:33:44:55") : CeaLink {
        override val name = "x"
        override val input: InputStream = ByteArrayInputStream(bytes)
        override val output: OutputStream = ByteArrayOutputStream()
        var closed = false
        override fun close() { closed = true }
    }

    @Test fun ok_hostileStreamsEndTheSession() = runBlocking {
        val frames = listOf(byteArrayOf(), byteArrayOf(0xA5.toByte()), byteArrayOf(0xA5.toByte(), -1, -1, 1),
            CeaFrame.encode("not json"), CeaFrame.encode("[1]"), CeaFrame.encode("{}").also { it[it.lastIndex]++ },
            CeaFrame.encode("""{"sessioncmd":"Closed","id":"F"}"""), ByteArray(100_000))
        for (f in frames) {
            val l = Raw(f)
            withTimeout(30_000) { CeaServer.serve(FakeListener(l), a, "app", onTrip = { false }, backup = {}) { _, _ -> error("no token may be asked") } }
            assertTrue(l.closed); assertNull(BtSession.state.value.connectedVin)
        }
    }

    @Test fun ok_disconnectMidHandshake() = runBlocking {
        for (at in 1..2) {
            val car = FakeCar()
            var n = 0
            val l = object : CeaLink by car {
                override val output: OutputStream = object : FilterOutputStream(car.output) {
                    override fun write(b: ByteArray) { if (++n > at) throw IOException("gone"); car.output.write(b) }
                }
            }
            withTimeout(30_000) { CeaServer.serve(FakeListener(l), a, "app", onTrip = { false }, backup = {}) { _, _ -> JSONObject().put("token", "T").put("token_signature", "S") } }
            assertTrue(car.closed); assertNull(BtSession.state.value.connectedVin)
        }
    }
}

package no.lionflow.app.api

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import android.content.ContextWrapper
import android.content.SharedPreferences
import no.lionflow.app.data.Keys
import no.lionflow.app.data.SecureStore
import no.lionflow.app.data.SettingsStore
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.io.IOException
import java.security.KeyStoreException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/** Renewing and signing in against a made-up server, with a key store that can be made to fail. */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [34], application = android.app.Application::class)
class TokenSaveTest {
    private class FakeKeys : Keys {
        @Volatile var key: SecretKey? = null
        @Volatile var lookupFails = false
        var creates = 0
        @Volatile var failAfterCreate = false
        /** Runs once, at the lookup that many from now. */
        var onFind: Pair<Int, () -> Unit>? = null
        override fun find(): SecretKey? {
            onFind?.let { (n, run) -> if (n > 1) onFind = n - 1 to run else { onFind = null; run() } }
            return if (lookupFails) throw KeyStoreException("Keystore down") else key
        }
        override fun create(): SecretKey {
            creates++
            lookupFails = failAfterCreate
            return KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { key = it }
        }
    }

    private val keys = FakeKeys()
    private val app = RuntimeEnvironment.getApplication()
    /** Runs once, right after the next read of the stored refresh token. */
    private var onRefreshRead: (() -> Unit)? = null
    private val context = object : ContextWrapper(app) {
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val real = app.getSharedPreferences(name, mode)
            return object : SharedPreferences by real {
                override fun getString(key: String, def: String?): String? = real.getString(key, def).also {
                    if (key == StellantisApi.K_REFRESH) onRefreshRead?.let { run -> onRefreshRead = null; run() }
                }
            }
        }
    }
    private val secure = SecureStore(context, SecureStore.MAIN_FILE, keys) {}
    private val api = StellantisApi(app, secure, SettingsStore(app))

    /** Runs when the server is asked, before it answers: (request is a token request) -> HTTP code. */
    private var server: (Boolean) -> Int = { 200 }
    private var others = "[]"
    /** How often the server was asked whose account this is. */
    private var customerAsked = 0

    @Before fun setUp() {
        Http.testClient = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val token = chain.request().url.encodedPath.endsWith("access_token")
            if (chain.request().url.encodedPath.endsWith("car-associations")) customerAsked++
            val code = server(token)
            val body = if (token) """{"access_token":"access2","refresh_token":"refresh2","expires_in":3600}""" else others
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }).build()
        secure.put(StellantisApi.K_REFRESH, "refresh1")
        secure.put(StellantisApi.K_ACCESS, "access1")
        secure.put(StellantisApi.K_EXPIRES, "0")
    }

    @After fun tearDown() { Http.testClient = null }

    private fun failure(block: suspend () -> Unit): Throwable? = runCatching { runBlocking { block() } }.exceptionOrNull()

    @Test fun unreadableAccessTokenAfter401IsNotASignOut() {
        secure.put(StellantisApi.K_EXPIRES, (System.currentTimeMillis() + 3_600_000).toString())
        server = { keys.lookupFails = true; 401 }
        val e = failure { api.loadUserInfo() }
        assertEquals(e.toString(), true, e is IOException)
    }

    @Test fun cancelledRenewalStillSavesTheToken() = runBlocking {
        val asked = CountDownLatch(1)
        val answer = CountDownLatch(1)
        server = { token -> if (token) { asked.countDown(); answer.await(5, TimeUnit.SECONDS) }; 200 }
        val job = launch(Dispatchers.Default) { api.loadUserInfo() }
        asked.await(5, TimeUnit.SECONDS)
        job.cancel()
        answer.countDown()
        job.join()
        assertEquals("refresh2", secure.get(StellantisApi.K_REFRESH))
    }

    @Test fun signOutDuringRenewalStaysSignedOut() {
        server = { token -> if (token) api.signOut(); 200 }
        val e = failure { api.loadUserInfo() }
        assertNull(secure.get(StellantisApi.K_REFRESH))
        assertNull(secure.get(StellantisApi.K_ACCESS))
        assertEquals(e.toString(), true, e is IOException)
    }

    @Test fun renewalNeverReplacesAFailingKey() {
        val good = keys.key
        server = { keys.key = SecretKeySpec(ByteArray(3), "AES"); 200 }
        failure { api.loadUserInfo() }
        assertEquals(1, keys.creates)
        keys.key = good
        assertEquals("refresh1", secure.get(StellantisApi.K_REFRESH))
    }

    @Test fun signInReplacesAFailingKey() {
        keys.key = SecretKeySpec(ByteArray(3), "AES")
        assertNull(failure { api.exchangeCode("code") })
        assertEquals(2, keys.creates)
        assertEquals("refresh2", secure.get(StellantisApi.K_REFRESH))
    }

    @Test fun signInStandsWhenOnlyTheAccessTokenCantBeSaved() {
        keys.key = SecretKeySpec(ByteArray(3), "AES")
        keys.failAfterCreate = true // the fault is back right after the key is replaced
        assertNull(failure { api.exchangeCode("code") })
        // Removed, not left over from the session before.
        assertNull(secure.stored(StellantisApi.K_ACCESS))
        assertNull(secure.stored(StellantisApi.K_EXPIRES))
        keys.lookupFails = false
        assertEquals("refresh2", secure.get(StellantisApi.K_REFRESH))
        assertNull(failure { api.loadUserInfo() })
    }

    @Test fun renewalFailsWhenTheAccessTokenCantBeSaved() {
        server = { keys.key = null; keys.failAfterCreate = true; 200 }
        val e = failure { api.loadUserInfo() }
        assertEquals(e.toString(), true, e is KeyStoreException)
    }

    @Test fun renewProfileAndCeaTokenDuringAFaultKeepTheSignIn() {
        keys.lookupFails = true
        for (call in listOf<suspend () -> Unit>({ api.renewProfile("", "peugeot", "NO") }, { api.ceaToken("", "peugeot", "NO", "data") })) {
            val e = failure(call)
            assertEquals(e.toString(), true, e is IOException)
        }
        keys.lookupFails = false
        assertEquals("refresh1", secure.get(StellantisApi.K_REFRESH))
    }

    @Test fun newSignInDuringRenewProfileIsNotADeadSignIn() {
        server = { secure.put(StellantisApi.K_REFRESH, "other"); 200 }
        val e = failure { api.renewProfile("", "peugeot", "NO") }
        assertEquals(e.toString(), true, e is IOException)
        assertEquals("other", secure.get(StellantisApi.K_REFRESH))
        assertEquals("access1", secure.get(StellantisApi.K_ACCESS))
    }

    @Test fun signInWhileTheTokenIsReadSendsNothing() {
        var asked = 0
        server = { asked++; 200 }
        keys.onFind = 3 to { secure.put(StellantisApi.K_REFRESH, "other") } // expiry, access, then the refresh token
        val e = failure { api.loadUserInfo() }
        assertEquals(e.toString(), true, e is IOException)
        assertEquals(0, asked)
        assertEquals("other", secure.get(StellantisApi.K_REFRESH))
    }

    @Test fun signInWhileTheNewerTokenIsReadSendsNothingMore() {
        var asked = 0
        server = {
            asked++
            secure.put(StellantisApi.K_REFRESH, "newer")
            keys.onFind = 1 to { secure.put(StellantisApi.K_REFRESH, "newest") }
            401
        }
        val e = failure { api.loadUserInfo() }
        assertEquals(e.toString(), true, e is IOException)
        assertEquals(1, asked)
        assertEquals("newest", secure.get(StellantisApi.K_REFRESH))
    }

    @Test fun signInWhileARefusedSignInIsForgottenIsKept() {
        server = { 401 }
        var signIn: Thread? = null
        no.lionflow.app.bluetooth.CeaLog.sink = { line ->
            if ("refused" in line) onRefreshRead = {
                signIn = kotlin.concurrent.thread { secure.put(StellantisApi.K_REFRESH, "other") }.also { it.join(500) }
            }
        }
        try { failure { api.renewProfile("", "peugeot", "NO") } } finally { no.lionflow.app.bluetooth.CeaLog.sink = {} }
        signIn!!.join()
        assertEquals("other", secure.get(StellantisApi.K_REFRESH))
    }

    @Test fun signOutWhileTheCarTokenRequestIsOutIsNotADeadSignIn() {
        secure.put(StellantisApi.K_EXPIRES, (System.currentTimeMillis() + 3_600_000).toString())
        server = { token -> if (token) 200 else { api.signOut(); 401 } }
        val e = failure { api.ceaToken("", "peugeot", "NO", "data") }
        assertEquals(e.toString(), true, e is IOException)
    }

    private val c1 = """[{"customer":"c1"}]"""
    @Test fun theCustomerIdIsStoredAlsoWhenTheRequestRenewedFirst() {
        others = c1
        assertNull(failure { api.loadUserInfo() })
        assertEquals("c1", api.customerId)
        assertEquals("refresh2", secure.get(StellantisApi.K_REFRESH))
    }

    private fun stillSignedIn() = secure.put(StellantisApi.K_EXPIRES, (System.currentTimeMillis() + 3_600_000).toString())

    @Test fun theCustomerIdGoesToTheAccountItWasAskedFor() {
        others = c1
        stillSignedIn()
        server = { secure.profile = "2"; 200 }
        assertNull(failure { api.loadUserInfo() })
        assertEquals("c1", secure.get(StellantisApi.K_CUSTOMER, ""))
        assertNull(secure.stored(StellantisApi.K_CUSTOMER, "2"))
    }

    @Test fun aSwitchBeforeTheRequestSendsNoneAsTheOtherAccount() {
        others = c1
        secure.put(StellantisApi.K_REFRESH, "r2", "2")
        secure.put(StellantisApi.K_ACCESS, "a2", "2")
        secure.put(StellantisApi.K_EXPIRES, (System.currentTimeMillis() + 3_600_000).toString(), "2")
        server = { token -> if (token) secure.profile = "2"; 200 } // switched while the first account renews
        failure { api.loadUserInfo() }
        assertEquals(0, customerAsked)
        assertNull(secure.stored(StellantisApi.K_CUSTOMER, ""))
        assertNull(secure.stored(StellantisApi.K_CUSTOMER, "2"))
    }

    @Test fun aSignOutWhileTheCustomerIdIsAskedForBringsNothingBack() {
        others = c1
        stillSignedIn()
        server = { api.signOut(); 200 }
        failure { api.loadUserInfo() }
        assertEquals(1, customerAsked)
        assertNull(secure.stored(StellantisApi.K_CUSTOMER))
    }

    @Test fun anotherAccountsTokenIsNotUsedAfterASwitchThereAndBack() = runBlocking {
        others = c1
        for (p in listOf("2", "3")) {
            secure.put(StellantisApi.K_REFRESH, "r$p", p)
            secure.put(StellantisApi.K_EXPIRES, "0", p)
        }
        stillSignedIn()
        val renewing = CountDownLatch(1)
        val answer = CountDownLatch(1)
        var renewals = 0
        server = { token ->
            if (token && ++renewals == 1) { renewing.countDown(); answer.await(5, TimeUnit.SECONDS) }
            else if (token) secure.profile = "" // back again while account 2 renews
            200
        }
        val other = launch(Dispatchers.Default) { api.renewProfile("3", "peugeot", "NO") } // holds the token lock
        renewing.await(5, TimeUnit.SECONDS)
        val load = launch(start = CoroutineStart.UNDISPATCHED) { runCatching { api.loadUserInfo() } } // for the first account
        secure.profile = "2"
        answer.countDown()
        other.join(); load.join()
        assertEquals(2, renewals)
        assertEquals(0, customerAsked)
        assertNull(secure.stored(StellantisApi.K_CUSTOMER, ""))
    }

    @Test fun anOldSignInsAnswerWithoutAnIdDoesNotCountForTheNewOne() {
        stillSignedIn()
        server = { secure.put(StellantisApi.K_REFRESH, "new"); 200 }
        assertNull(failure { api.loadUserInfo() })
        assertEquals(true, api.needsCustomerId)
    }

    @Test fun onlyAListCountsAsAnAnswer() {
        stillSignedIn()
        for (body in listOf("{}", "<html>", "")) {
            others = body
            failure { api.loadUserInfo() }
            assertEquals(body, true, api.needsCustomerId)
        }
        others = "[]"
        assertNull(failure { api.loadUserInfo() })
        assertEquals(false, api.needsCustomerId)
    }
}

package no.lionflow.app.ui

import android.app.Application
import android.os.Looper
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.lifecycle.viewModelScope
import java.security.Security
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import no.lionflow.app.api.Http
import no.lionflow.app.api.StellantisApi
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/** A new key leaves the sign-in without its customer id: the app loads it again, or the remote setup card stays away. */
@RunWith(RobolectricTestRunner::class)
@Config(application = AccountTestApp::class, sdk = [34])
@ConscryptMode(ConscryptMode.Mode.OFF)
class CustomerIdTest {
    private val app get() = RuntimeEnvironment.getApplication() as AccountTestApp
    private val viewModels = mutableListOf<AppViewModel>()

    @Volatile private var onRenewal = {}

    @Before fun setUp() {
        Http.testClient = OkHttpClient.Builder().addInterceptor { c ->
            val path = c.request().url.encodedPath
            val (code, body) = if (path.endsWith("car-associations")) 200 to """[{"customer":"c1"}]"""
                else if (path.endsWith("access_token")) { onRenewal(); 200 to """{"access_token":"a","refresh_token":"new","expires_in":3600}""" }
                else 200 to "{}"
            Response.Builder().request(c.request()).protocol(Protocol.HTTP_1_1).code(code).message("x")
                .body(body.toResponseBody(null)).build()
        }.build()
        app.secure.put(StellantisApi.K_REFRESH, "r")
        app.secure.put(StellantisApi.K_ACCESS, "a")
        app.secure.put(StellantisApi.K_EXPIRES, (System.currentTimeMillis() + 3_600_000).toString())
    }

    @After fun tearDown() {
        // Before the made-up client goes: a late job must not reach the real server.
        viewModels.forEach { it.viewModelScope.cancel() }
        idle()
        Http.testClient = null
        Security.removeProvider("AndroidKeyStore")
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun waitFor(what: String, done: () -> Boolean) {
        repeat(500) { idle(); if (done()) return; Thread.sleep(10) }
        fail("timeout: $what")
    }
    private fun screen() = AppViewModel(app as Application).also { viewModels += it; idle() }

    @Test fun theRemoteCardComesBackAfterANewKeyDuringARenewal() {
        app.secure.put(StellantisApi.K_CUSTOMER, "c1")
        app.secure.put(StellantisApi.K_EXPIRES, "0")
        onRenewal = { keys.clear() } // the key store loses the key while the request is out
        runBlocking { app.api.vehicles() } // as the widget does in the background
        assertTrue("still signed in", app.api.isSignedIn)
        assertNull(app.api.customerId)
        val vm = screen()
        // What the card does: it draws again only when what it read has changed.
        val card = derivedStateOf { !vm.remoteReady && vm.remotePossible }
        waitFor("remote setup card") { Snapshot.sendApplyNotifications(); card.value }
    }
}

package no.lionflow.app.ui

import android.app.Application
import android.os.Looper
import androidx.lifecycle.viewModelScope
import java.security.Security
import kotlinx.coroutines.cancel
import no.lionflow.app.LionFlowApp
import no.lionflow.app.api.Http
import no.lionflow.app.api.RemoteControl
import no.lionflow.app.api.StellantisApi
import no.lionflow.app.data.SecureStore
import no.lionflow.app.data.SettingsStore
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

class AccountTestApp : LionFlowApp() {
    override fun onCreate() {
        Security.removeProvider("AndroidKeyStore")
        Security.addProvider(Fake()) // the key store of SwitchCarTest
        // Nothing reaches a network.
        Http.testClient = OkHttpClient.Builder().addInterceptor { c ->
            Response.Builder().request(c.request()).protocol(Protocol.HTTP_1_1).code(500).message("x")
                .body("".toResponseBody(null)).build()
        }.build()
        settings = SettingsStore(this)
        no.lionflow.app.ui.l10n.L10n.init(this, "en")
        no.lionflow.app.ui.l10n.TimeFmt.setPreference(this, "24")
        secure = SecureStore(this)
        api = StellantisApi(this, secure, settings)
        no.lionflow.app.bluetooth.BtWiring.init(this) // or a car from another test class would stay selected
        remote = RemoteControl(api, secure)
        no.lionflow.app.model.ChargePower.init(this, settings, null)
        no.lionflow.app.model.ChargeLog.init(this, null)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(application = AccountTestApp::class, sdk = [34])
@ConscryptMode(ConscryptMode.Mode.OFF)
class SwitchAccountTest {
    private val app get() = RuntimeEnvironment.getApplication() as AccountTestApp

    private val viewModels = mutableListOf<AppViewModel>()

    @After fun tearDown() {
        // Before the made-up client goes: a late job must not reach the real server.
        viewModels.forEach { it.viewModelScope.cancel() }
        shadowOf(Looper.getMainLooper()).idle()
        Http.testClient = null
        Security.removeProvider("AndroidKeyStore")
    }

    private fun signIn(profile: String) = app.secure.put(StellantisApi.K_REFRESH, "r", profile)

    @Test fun aSignedOutAccountLeavesTheList() {
        signIn("a2")
        app.secure.profile = ""
        app.settings.saveAccounts(listOf(SettingsStore.Account("", "peugeot", "NO"), SettingsStore.Account("a2", "opel", "DE")))
        app.settings.activeAccount = ""
        val vm = AppViewModel(app as Application).also { viewModels += it }
        shadowOf(Looper.getMainLooper()).idle()
        vm.switchTo("a2", null)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("a2"), app.settings.accounts().map { it.id })
    }
}

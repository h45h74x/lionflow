package no.lionflow.app.ui

import android.app.Application
import android.os.Looper
import androidx.lifecycle.viewModelScope
import java.security.Key
import java.security.Provider
import java.security.Security
import java.security.spec.AlgorithmParameterSpec
import javax.crypto.KeyGeneratorSpi
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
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

/** An in-memory AndroidKeyStore, so the app's own SecureStore works here and its lookups can be made to fail. */
internal var accountKey: SecretKey? = null
private var accountKeys = 0
private var accountLookupFails: () -> Boolean = { false }

class AccountKeyStore : java.security.KeyStoreSpi() {
    override fun engineGetKey(a: String, p: CharArray?): Key? =
        if (accountLookupFails()) throw java.security.UnrecoverableKeyException("down") else accountKey
    override fun engineLoad(s: java.io.InputStream?, p: CharArray?) {}
    override fun engineStore(s: java.io.OutputStream?, p: CharArray?) {}
    override fun engineGetCertificateChain(a: String) = null
    override fun engineGetCertificate(a: String) = null
    override fun engineGetCreationDate(a: String) = null
    override fun engineSetKeyEntry(a: String, k: Key, p: CharArray?, c: Array<out java.security.cert.Certificate>?) {}
    override fun engineSetKeyEntry(a: String, k: ByteArray, c: Array<out java.security.cert.Certificate>?) {}
    override fun engineSetCertificateEntry(a: String, c: java.security.cert.Certificate) {}
    override fun engineDeleteEntry(a: String) {}
    override fun engineAliases() = java.util.Collections.enumeration(listOf<String>())
    override fun engineContainsAlias(a: String) = accountKey != null
    override fun engineSize() = 1
    override fun engineIsKeyEntry(a: String) = accountKey != null
    override fun engineIsCertificateEntry(a: String) = false
    override fun engineGetCertificateAlias(c: java.security.cert.Certificate) = null
}
class AccountKeyGenerator : KeyGeneratorSpi() {
    override fun engineInit(r: java.security.SecureRandom?) {}
    override fun engineInit(s: AlgorithmParameterSpec?, r: java.security.SecureRandom?) {}
    override fun engineInit(n: Int, r: java.security.SecureRandom?) {}
    override fun engineGenerateKey(): SecretKey = SecretKeySpec(ByteArray(32).also { it[0] = (++accountKeys).toByte() }, "AES").also { accountKey = it }
}
class AccountKeyProvider : Provider("AndroidKeyStore", 1.0, "fake") {
    init {
        put("KeyStore.AndroidKeyStore", AccountKeyStore::class.java.name)
        put("KeyGenerator.AES", AccountKeyGenerator::class.java.name)
    }
}

class AccountTestApp : LionFlowApp() {
    override fun onCreate() {
        Security.removeProvider("AndroidKeyStore")
        Security.addProvider(AccountKeyProvider())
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
        accountLookupFails = { false }
        Http.testClient = null
        Security.removeProvider("AndroidKeyStore")
    }

    private fun signIn(profile: String) = app.secure.put(StellantisApi.K_REFRESH, "r", profile)

    /** Two accounts, the first one open; returns the accounts left after switching to the second. */
    private fun switchAway(failedLookup: Int = 0): List<String> {
        app.secure.profile = ""
        app.settings.saveAccounts(listOf(SettingsStore.Account("", "peugeot", "NO"), SettingsStore.Account("a2", "opel", "DE")))
        app.settings.activeAccount = ""
        val vm = AppViewModel(app as Application).also { viewModels += it }
        shadowOf(Looper.getMainLooper()).idle()
        var n = 0
        accountLookupFails = { ++n == failedLookup }
        try { vm.switchTo("a2", null) } finally { accountLookupFails = { false } }
        shadowOf(Looper.getMainLooper()).idle()
        return app.settings.accounts().map { it.id }
    }

    @Test fun oneFailedLookupDuringASwitchKeepsBothAccounts() {
        signIn(""); signIn("a2")
        for (first in 1..12) assertEquals("lookup $first", listOf("", "a2"), switchAway(first))
    }

    @Test fun aSignedOutAccountLeavesTheList() {
        signIn("a2")
        assertEquals(listOf("a2"), switchAway())
    }
}

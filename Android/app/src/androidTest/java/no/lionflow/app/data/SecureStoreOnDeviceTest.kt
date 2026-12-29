package no.lionflow.app.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.test.platform.app.InstrumentationRegistry
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [SecureStore] against the phone's real key store. It replaces and deletes the key and clears the stored values, so it
 * runs only in the debug package, and only when no values are stored there.
 */
class SecureStoreOnDeviceTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val alias = "lionflow_master_key"
    private val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private val files = SecureStore.FILES
        .map { context.getSharedPreferences(it, Context.MODE_PRIVATE) }
    private var mayDelete = false

    @Before
    fun refuseToTouchRealData() {
        // check, not an assumption: the runner reports skipped tests as OK. A signed-out app stores nothing by itself.
        check(context.packageName == "no.lionflow.app.debug") { "Refusing to delete data of ${context.packageName}" }
        check(files.all { it.all.isEmpty() }) {
            "Refusing to run: the debug app has stored values. If nobody needs them, clear the data of no.lionflow.app.debug."
        }
        mayDelete = true
        keyStore.deleteEntry(alias)
    }

    // JUnit runs this also when the check above failed.
    @After
    fun clean() {
        if (!mayDelete) return
        keyStore.deleteEntry(alias)
        files.forEach { assertTrue(it.edit().clear().commit()) }
    }

    private fun generate(mode: String, padding: String): SecretKey {
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(mode)
                .setEncryptionPaddings(padding)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun gcmKey() = generate(KeyProperties.BLOCK_MODE_GCM, KeyProperties.ENCRYPTION_PADDING_NONE)

    @Test fun writtenValueIsReadBack() {
        val store = SecureStore(context)
        store.put("a", "secret æøå")
        assertEquals("secret æøå", store.get("a"))
        assertEquals("secret æøå", SecureStore(context).get("a"))
    }

    @Test fun aValueOfOneMegabyteIsReadBack() {
        val big = "trip øæå €😀 ".repeat(80_000)
        SecureStore(context, SecureStore.BT_FILE, large = true).put("trips", big, strict = true)
        assertEquals(big, SecureStore(context, SecureStore.BT_FILE, large = true).get("trips"))
    }

    @Test fun onlySignInReplacesUnusableKey() {
        val store = SecureStore(context)
        store.put("old", "before")
        generate(KeyProperties.BLOCK_MODE_CBC, KeyProperties.ENCRYPTION_PADDING_PKCS7)

        assertThrows(Exception::class.java) { store.put("new", "after") }
        assertNull(store.stored("new"))
        // Nor may a token renewal replace the key.
        assertThrows(Exception::class.java) { store.put("new", "after", vital = true) }
        assertNull(store.stored("new"))

        store.put("new", "after", vital = true, signIn = true)
        assertEquals("after", store.get("new"))
        assertNull(store.get("old"))
        assertNotNull(store.stored("old"))
    }

    @Test fun deletedKeyIsMadeAgainOnlyForVitalWrite() {
        val store = SecureStore(context)
        store.put("old", "before")
        keyStore.deleteEntry(alias)

        assertNull(store.get("old"))
        assertFalse(keyStore.containsAlias(alias))
        assertThrows(IllegalStateException::class.java) { store.put("new", "after") }
        assertFalse(keyStore.containsAlias(alias))

        store.put("new", "after", vital = true)
        assertTrue(keyStore.containsAlias(alias))
        assertEquals("after", store.get("new"))
    }

    @Test fun generatingAKeyReplacesTheOneWithTheSameAlias() {
        val plain = "text".toByteArray()
        val encrypt = Cipher.getInstance("AES/GCM/NoPadding")
        encrypt.init(Cipher.ENCRYPT_MODE, gcmKey())
        val sealed = encrypt.doFinal(plain)
        fun decrypt(): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, keyStore.getKey(alias, null), GCMParameterSpec(128, encrypt.iv))
            return cipher.doFinal(sealed)
        }
        assertArrayEquals(plain, decrypt())

        gcmKey()
        assertThrows(AEADBadTagException::class.java) { decrypt() }
    }
}

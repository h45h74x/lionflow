package no.lionflow.app.data

import java.security.KeyStoreException
import java.security.Provider
import java.security.Security
import java.security.spec.AlgorithmParameterSpec
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.CipherSpi
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/** Stands for a key in the Android Keystore: [LimitedCipher] takes only these. */
private class KeystoreKey(real: SecretKey) : SecretKey by real

/** Android 9's Keystore: a large value is encrypted without an error and can never be read again. */
class LimitedCipher : CipherSpi() {
    private val real = Cipher.getInstance("AES/GCM/NoPadding", "SunJCE")
    private var decrypting = false
    private fun init(mode: Int, key: java.security.Key, params: AlgorithmParameterSpec?) {
        if (key.javaClass.simpleName != "KeystoreKey") throw java.security.InvalidKeyException("not a Keystore key")
        decrypting = mode == Cipher.DECRYPT_MODE
        val raw = javax.crypto.spec.SecretKeySpec(key.encoded, "AES")
        if (params == null) real.init(mode, raw) else real.init(mode, raw, params)
    }
    override fun engineInit(m: Int, k: java.security.Key, r: java.security.SecureRandom?) = init(m, k, null)
    override fun engineInit(m: Int, k: java.security.Key, p: AlgorithmParameterSpec?, r: java.security.SecureRandom?) = init(m, k, p)
    override fun engineInit(m: Int, k: java.security.Key, p: java.security.AlgorithmParameters?, r: java.security.SecureRandom?) = init(m, k, null)
    override fun engineDoFinal(input: ByteArray, off: Int, len: Int): ByteArray {
        if (decrypting && len > LIMIT) throw AEADBadTagException("Keystore: verification failed")
        return real.doFinal(input, off, len)
    }
    override fun engineDoFinal(i: ByteArray, o: Int, l: Int, out: ByteArray, oo: Int) = engineDoFinal(i, o, l).also { it.copyInto(out, oo) }.size
    override fun engineUpdate(i: ByteArray, o: Int, l: Int): ByteArray = real.update(i, o, l)
    override fun engineUpdate(i: ByteArray, o: Int, l: Int, out: ByteArray, oo: Int) = real.update(i, o, l, out, oo)
    override fun engineUpdateAAD(src: ByteArray, o: Int, l: Int) = real.updateAAD(src, o, l)
    override fun engineSetMode(mode: String?) {}
    override fun engineSetPadding(padding: String?) {}
    override fun engineGetBlockSize() = 16
    override fun engineGetOutputSize(n: Int) = real.getOutputSize(n)
    override fun engineGetIV(): ByteArray? = real.iv
    override fun engineGetParameters(): java.security.AlgorithmParameters? = real.parameters
    companion object { const val LIMIT = 100_000 }
}

private class Limit : Provider("LimitedKeystore", 1.0, "test") {
    init { put("Cipher.AES/GCM/NoPadding", LimitedCipher::class.java.name) }
}

@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [34], application = android.app.Application::class)
class LargeValueTest {
    private val keys = object : Keys {
        var key: SecretKey? = null
        var down = false
        override fun find(): SecretKey? { if (down) throw KeyStoreException("Keystore down"); return key }
        override fun create(): SecretKey = KeystoreKey(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()).also { key = it }
    }
    private val app get() = RuntimeEnvironment.getApplication()
    private fun store(large: Boolean = true) = SecureStore(app, SecureStore.BT_FILE, keys, large) {}
    private val prefs get() = app.getSharedPreferences(SecureStore.BT_FILE, 0)
    private val big = "trip øæå €😀 ".repeat(80_000) // over 1 MB

    @Before fun limit() { Security.insertProviderAt(Limit(), 1) }
    @After fun unlimit() { Security.removeProvider("LimitedKeystore") }

    @Test fun valuesOfEverySizeComeBack() {
        for (value in listOf("", "a", "æøå €😀", big)) {
            store().put("v", value, strict = true)
            assertEquals(value, store().get("v"))
        }
    }

    @Test fun theLargePartDoesNotPassTheKeyStore() {
        store(large = false).put("v", big)
        assertNull("the fake key store has the limit", store().get("v"))
        store().put("v", big, strict = true)
        val (version, key, body) = prefs.getString("v", null)!!.split(':')
        assertEquals("v1", version)
        assertTrue("only the value's own key is sealed by the Keystore: ${key.length}", key.length < 200)
        assertTrue(body.length > big.length)
        assertEquals(big, store().get("v"))
    }

    @Test fun aValueInTheOldFormIsReadAndRewrittenAtItsNextWrite() {
        store(large = false).put("v", "old", strict = true)
        val old = prefs.getString("v", null)!!
        assertEquals("old", store().get("v"))
        assertEquals("a read writes nothing", old, prefs.getString("v", null))
        store().put("v", "new", strict = true)
        assertTrue(prefs.getString("v", null)!!.startsWith("v1:"))
        assertEquals("new", store().get("v"))
    }

    @Test fun aChangedCharacterMakesTheValueUnreadable() {
        store().put("v", "a value of some length", strict = true)
        val good = prefs.getString("v", null)!!
        for (at in listOf(0, 10, good.indexOf(':', 3) - 10, good.length - 10)) {
            prefs.edit().putString("v", good.replaceRange(at, at + 1, if (good[at] == 'A') "B" else "A")).commit()
            assertNull("at $at", store().get("v"))
        }
    }

    @Test fun theSameValueIsStoredDifferentlyEachTime() {
        store().put("v", "x", strict = true)
        val first = prefs.getString("v", null)!!.split(':')
        store().put("v", "x", strict = true)
        val second = prefs.getString("v", null)!!.split(':')
        assertNotEquals(first[1], second[1])
        assertNotEquals(first[2], second[2])
    }

    @Test fun aKeyStoreThatDoesNotAnswerIsAFaultAsBefore() {
        store().put("v", "kept", strict = true)
        val raw = prefs.getString("v", null)
        keys.down = true
        assertNull(store().get("v"))
        assertThrows(Exception::class.java) { store().put("v", "new", strict = true) }
        assertEquals(raw, prefs.getString("v", null))
        keys.down = false
        assertEquals("kept", store().get("v"))
    }
}

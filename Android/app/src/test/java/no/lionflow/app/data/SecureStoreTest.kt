package no.lionflow.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.security.KeyStoreException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [34], application = android.app.Application::class)
class SecureStoreTest {
    private class FakeKeys : Keys {
        @Volatile var key: SecretKey? = null
        var lookupFails = false
        @Volatile var creates = 0
        var onMissing = {}

        override fun find(): SecretKey? {
            if (lookupFails) throw KeyStoreException("Keystore down")
            return key ?: run { onMissing(); null }
        }

        @Volatile var createFails = false

        override fun create(): SecretKey {
            if (createFails) throw KeyStoreException("no new key")
            val made = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            synchronized(this) { creates++; key = made }
            lookupFails = false
            return made
        }
    }

    private val keys = FakeKeys()
    private var waits = 0
    private var onWait: () -> Unit = {}
    private fun store(file: String = SecureStore.MAIN_FILE) =
        SecureStore(RuntimeEnvironment.getApplication(), file, keys) { waits++; onWait() }

    /** A store holding one value, after which the key goes missing. */
    private fun storedThenKeyLost(file: String = SecureStore.MAIN_FILE): SecretKey {
        store(file).put("pin", "1234")
        val key = keys.key!!
        keys.key = null
        keys.creates = 0
        return key
    }

    @Test fun readWithNoKeyChangesNothing() {
        val key = storedThenKeyLost()
        assertNull(store().get("pin"))
        assertNotNull(store().stored("pin"))
        assertNull(store().get("pin"))
        assertEquals(0, keys.creates)
        keys.key = key
        assertEquals("1234", store().get("pin"))
    }

    @Test fun readWithFailingKeystoreChangesNothing() {
        store().put("pin", "1234")
        keys.lookupFails = true
        assertNull(store().get("pin"))
        assertEquals(1, keys.creates)
        keys.lookupFails = false
        assertEquals("1234", store().get("pin"))
    }

    @Test fun firstWriteCreatesOneKey() {
        store().put("a", "1")
        store().put("b", "2")
        assertEquals(1, keys.creates)
        assertEquals("1", store().get("a"))
    }

    @Test fun twoStoresAtOnceCreateOneKey() {
        // Both look the key up before either has made it, unless the lookup and the creation are locked together.
        val both = CountDownLatch(2)
        keys.onMissing = { both.countDown(); both.await(500, TimeUnit.MILLISECONDS) }
        val main = store()
        val door = store(SecureStore.DOOR_FILE)
        listOf(thread { main.put("a", "1") }, thread { door.put("b", "2") }).forEach { it.join() }
        assertEquals(1, keys.creates)
        assertEquals("1", main.get("a"))
        assertEquals("2", door.get("b"))
    }

    @Test fun ordinaryWriteWithNoKeyFailsAndKeepsOldValues() {
        val key = storedThenKeyLost()
        assertThrows(Exception::class.java) { store().put("log", "line") }
        assertEquals(0, keys.creates)
        keys.key = key
        assertEquals("1234", store().get("pin"))
    }

    @Test fun removingNeedsNoKey() {
        storedThenKeyLost()
        store().put("pin", null)
        assertNull(store().stored("pin"))
        assertEquals(0, keys.creates)
    }

    @Test fun doorStoreCountsAsStoreWithValues() {
        storedThenKeyLost(SecureStore.DOOR_FILE)
        assertThrows(Exception::class.java) { store().put("log", "line") }
        assertEquals(0, keys.creates)
    }

    @Test fun newRefreshTokenIsSavedEvenWithNoKey() {
        storedThenKeyLost()
        store().put("refresh", "new", vital = true)
        assertEquals(1, keys.creates)
        assertEquals("new", store().get("refresh"))
    }

    @Test fun renewalNeverReplacesKeyWhenKeystoreFails() {
        store().put("refresh", "old")
        keys.lookupFails = true
        assertThrows(Exception::class.java) { store().put("refresh", "new", vital = true) }
        assertEquals(1, keys.creates)
        keys.lookupFails = false
        assertEquals("old", store().get("refresh"))
    }

    @Test fun signInAfterKeyIsGoneWorks() {
        storedThenKeyLost()
        store().put("refresh", "new", vital = true, signIn = true)
        store().put("pin", "5678")
        assertEquals("new", store().get("refresh"))
        assertEquals("5678", store().get("pin"))
    }

    @Test fun signInReplacesKeyThatCannotBeLookedUp() {
        store().put("pin", "1234")
        keys.lookupFails = true
        store().put("refresh", "new", vital = true, signIn = true)
        assertEquals("new", store().get("refresh"))
        assertNull(store().get("pin"))
    }

    @Test fun signInReplacesKeyThatCannotEncrypt() {
        keys.key = javax.crypto.spec.SecretKeySpec(ByteArray(3), "AES") // found, but no cipher takes it
        store().put("refresh", "new", vital = true, signIn = true)
        assertEquals("new", store().get("refresh"))
    }

    @Test fun tokenSaveOutlastsShortKeystoreFault() {
        store().put("refresh", "old")
        keys.lookupFails = true
        onWait = { if (waits == 2) keys.lookupFails = false }
        store().put("refresh", "new", vital = true)
        assertEquals(1, keys.creates)
        assertEquals("new", store().get("refresh"))
    }

    @Test fun tokenSaveWaitsForKeyThatLooksMissing() {
        val key = storedThenKeyLost()
        onWait = { if (waits == 2) keys.key = key }
        store().put("refresh", "new", vital = true)
        assertEquals(0, keys.creates)
        assertEquals("1234", store().get("pin"))
        assertEquals("new", store().get("refresh"))
    }

    @Test fun signInDuringShortFaultKeepsTheOtherAccount() {
        store().put("refresh", "second", "a2")
        keys.lookupFails = true
        onWait = { keys.lookupFails = false }
        store().put("refresh", "new", vital = true, signIn = true)
        assertEquals(1, keys.creates)
        assertEquals("second", store().get("refresh", "a2"))
    }

    @Test fun oldKeyStaysWhenNoNewOneCanBeMade() {
        store().put("pin", "1234")
        val key = keys.key
        keys.lookupFails = true
        keys.createFails = true
        assertThrows(Exception::class.java) { store().put("refresh", "new", vital = true, signIn = true) }
        assertEquals(key, keys.key)
    }

    @Test fun ordinaryWriteDoesNotWait() {
        storedThenKeyLost()
        assertThrows(Exception::class.java) { store().put("log", "line") }
        assertEquals(0, waits)
    }

    @Test fun readsDoNotWaitForAVitalWrite() {
        val main = store()
        main.put("pin", "1234")
        val key = keys.key!!
        keys.key = null
        val waiting = CountDownLatch(1)
        val release = CountDownLatch(1)
        onWait = { waiting.countDown(); release.await(5, TimeUnit.SECONDS) }
        val writer = thread { main.put("refresh", "new", vital = true) }
        waiting.await(5, TimeUnit.SECONDS)
        keys.key = key
        var read: String? = null
        val reader = thread { read = main.get("pin") }
        reader.join(1000)
        val value = read
        release.countDown()
        writer.join()
        assertEquals("1234", value)
    }

    @Test fun readsDoNotWaitForAWriteThatWaitsForTheKeyStore() {
        val main = store()
        main.put("pin", "1234")
        val key = keys.key
        keys.key = null
        val inKeyStore = CountDownLatch(1)
        val release = CountDownLatch(1)
        keys.onMissing = { keys.onMissing = {}; inKeyStore.countDown(); release.await(5, TimeUnit.SECONDS) }
        val slow = thread { runCatching { store(SecureStore.DOOR_FILE).put("secret", "x") } }
        inKeyStore.await(5, TimeUnit.SECONDS)
        keys.key = key
        val remover = thread { main.put("log", null) } // needs no key, so it reaches the write lock
        remover.join(200)
        var read: String? = null
        thread { read = main.get("pin") }.join(1000)
        val value = read
        release.countDown()
        slow.join(); remover.join()
        assertEquals("1234", value)
    }

    @Test fun bluetoothWriteWithNoKeyThrowsAndMakesNone() {
        storedThenKeyLost()
        for (file in listOf(SecureStore.BT_FILE, SecureStore.BT_BACKUP_FILE)) {
            assertThrows(Exception::class.java) { store(file).put("trip", "t", strict = true) }
            assertNull(store(file).stored("trip"))
        }
        assertEquals(0, keys.creates)
    }

    @Test fun bluetoothValuesAloneKeepTheKeyFromBeingReplaced() {
        for (file in listOf(SecureStore.BT_FILE, SecureStore.BT_BACKUP_FILE)) {
            store(file).put("trip", "t", strict = true)
            val key = keys.key
            keys.key = null
            keys.creates = 0
            assertThrows(Exception::class.java) { store().put("log", "line") }
            assertEquals(0, keys.creates)
            keys.key = key
            store(file).put("trip", null)
        }
    }

    @Test fun strictWriteThatIsNoLongerWantedStoresNothing() {
        assertEquals(false, store().put("a", "1", strict = true) { false })
        assertNull(store().stored("a"))
    }

    @Test fun noNewKeyNoClearing() {
        store(SecureStore.BT_FILE).put("trip", "t", strict = true)
        val raw = store(SecureStore.BT_FILE).stored("trip")
        keys.lookupFails = true
        keys.createFails = true
        assertThrows(Exception::class.java) { store().put("refresh", "new", vital = true, signIn = true) }
        assertEquals(raw, store(SecureStore.BT_FILE).stored("trip"))
    }

    @Test fun bluetoothWriteOvertakenByANewKeyDoesNotReachTheDisk() {
        val bt = store(SecureStore.BT_FILE)
        bt.put("a", "1", strict = true)
        assertThrows(Exception::class.java) {
            bt.put("trip", "t", strict = true) { keys.key = null; store().put("refresh", "r", vital = true); true }
        }
        assertNull(bt.stored("trip"))
    }
}

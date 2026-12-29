package no.lionflow.app.bluetooth

import android.content.Context
import no.lionflow.app.data.SecureStore

/** Encrypted storage in its own prefs file, so signing out (which clears "lf_secure") never touches it. */
class SecureBtStorage(ctx: Context, file: String = FILE) : BtStorage {
    private val store = SecureStore(ctx, file, large = true)

    @Synchronized override fun get(key: String): String? {
        val stored = store.stored(key) != null
        // One decrypt attempt: a second one could succeed and report the value as missing.
        return store.get(key) ?: if (stored) throw UnreadableException() else null
    }

    @Synchronized override fun put(key: String, value: String?) {
        store.put(key, value, strict = true)
        // Older versions listed the keys in one value: it goes with the first delete, so that nothing names the car.
        if (value == null && store.stored(INDEX) != null) store.put(INDEX, null)
    }

    @Synchronized override fun delete(keys: Collection<String>) = store.removeAll(keys + INDEX)

    /** The entries name themselves: nothing to damage, and the same answer when the key store fails. */
    override fun keys(): Set<String> = store.names() - INDEX

    companion object {
        const val FILE = SecureStore.BT_FILE
        private const val INDEX = "_keys"
    }
}

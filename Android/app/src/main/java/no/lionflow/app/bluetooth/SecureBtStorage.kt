package no.lionflow.app.bluetooth

import android.content.Context
import no.lionflow.app.data.SecureStore

/** Encrypted storage in its own prefs file, so signing out (which clears "lf_secure") never touches it. */
class SecureBtStorage(ctx: Context, file: String = FILE) : BtStorage {
    private val store = SecureStore(ctx, file)

    @Synchronized override fun get(key: String): String? {
        val stored = store.has(key)
        // One decrypt attempt: a second one could succeed and report the value as missing.
        return store.get(key) ?: if (stored) throw UnreadableException() else null
    }

    @Synchronized override fun put(key: String, value: String?) {
        val keys = keys().toMutableSet() // read first: with an unreadable index nothing is written
        fun index() = store.put(INDEX, keys.joinToString("\n"), now = true, strict = true)
        // A listed key without a value is harmless, a value without its key is not: the index is written first
        // for an add and last for a delete.
        if (value != null && keys.add(key)) index()
        store.put(key, value, now = true, strict = true)
        // The value is gone, so the delete has worked even when the index can't be written.
        if (value == null && keys.remove(key)) runCatching { index() }
    }

    @Synchronized override fun keys(): Set<String> =
        get(INDEX)?.split('\n')?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()

    companion object {
        const val FILE = "lf_bluetooth"
        private const val INDEX = "_keys"
    }
}

package no.lionflow.app.bluetooth

import android.content.Context
import no.lionflow.app.data.SecureStore

/** Encrypted storage in its own prefs file, so signing out (which clears "lf_secure") never touches it. */
class SecureBtStorage(ctx: Context, file: String = FILE) : BtStorage {
    private val store = SecureStore(ctx, file)

    @Synchronized override fun get(key: String): String? = store.get(key)

    @Synchronized override fun put(key: String, value: String?) {
        val keys = keys().toMutableSet()
        if (if (value == null) keys.remove(key) else keys.add(key)) store.put(INDEX, keys.joinToString("\n"), now = true)
        store.put(key, value, now = true)
    }

    @Synchronized override fun keys(): Set<String> =
        store.get(INDEX)?.split('\n')?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()

    companion object {
        const val FILE = "lf_bluetooth"
        private const val INDEX = "_keys"
    }
}

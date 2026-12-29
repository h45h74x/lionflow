package no.lionflow.app.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.IOException
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Small encrypted key/value store. Values are encrypted with AES-256-GCM using a key
 * that lives in the Android Keystore (hardware-backed where the phone supports it),
 * so tokens, the OTP state and the security code never sit on disk in plain text.
 *
 * With [large], each value has an AES key of its own and only that key goes through the Keystore: Android 9 encrypts
 * values above about 114-228 kB without an error and can't read them back.
 */
class SecureStore internal constructor(context: Context, file: String, private val keys: Keys, private val large: Boolean = false, private val pause: () -> Unit = { Thread.sleep(250) }) {
    constructor(context: Context, file: String = MAIN_FILE, large: Boolean = false) : this(context, file, AndroidKeys, large)

    companion object {
        const val MAIN_FILE = "lf_secure"
        const val DOOR_FILE = "lf_door_secure"
        const val BT_FILE = "lf_bluetooth"
        const val BT_BACKUP_FILE = "lf_bluetooth_trip_backup"
        /** Starts a value stored with [large]; ':' is not in Base64, so no value of the other form starts like this. */
        private const val V1 = "v1:"
        /** Every file whose values are encrypted with the one key: a new key makes all of them unreadable. */
        val FILES = listOf(MAIN_FILE, DOOR_FILE, BT_FILE, BT_BACKUP_FILE)
        private val KEY_LOCK = Any()
        /** Counts the keys made since the app started, so a write can tell that its key has been replaced. Under [KEY_LOCK]. */
        private var keysMade = 0
    }

    private val app = context.applicationContext
    private val prefs = context.getSharedPreferences(file, Context.MODE_PRIVATE)

    /** Which account's keys are used. "" is the first account (keys kept as before); others are stored as "<id>@<name>". */
    @Volatile var profile: String = ""
    private fun k(name: String, prof: String = profile) = if (prof.isEmpty()) name else "$prof@$name"

    private fun seal(key: SecretKey, value: String): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
    }

    private fun open(key: SecretKey, sealed: String): String {
        val bytes = decode(sealed)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
        return String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)
    }

    private fun encode(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)
    private fun decode(text: String) = Base64.decode(text, Base64.NO_WRAP)

    /**
     * Encrypts [value], making the key first if there is none. A missing key with stored values may well be a passing
     * fault (Android 11 and older can't tell the two apart), so only a [vital] value is worth giving those up for,
     * and only when the fault hasn't passed after about a second.
     */
    private fun encrypt(value: String, vital: Boolean, signIn: Boolean): Pair<ByteArray, Int> {
        if (vital) repeat(4) {
            try { return encryptOnce(value, vital = false, signIn = false) } catch (e: Exception) { pause() }
        }
        return encryptOnce(value, vital, signIn)
    }

    private fun encryptOnce(value: String, vital: Boolean, signIn: Boolean): Pair<ByteArray, Int> = synchronized(KEY_LOCK) {
        try {
            val key = keys.find() ?: run {
                check(vital || FILES.all { app.getSharedPreferences(it, Context.MODE_PRIVATE).all.isEmpty() }) {
                    "The key for the stored values is missing"
                }
                newKey()
            }
            seal(key, value) to keysMade
        } catch (e: Exception) {
            if (!signIn) throw e
            // The key is broken for good, or signing in could never work again. The new one takes its place under the
            // same name, so the old one stays if it can't be made.
            seal(newKey(), value) to keysMade
        }
    }

    /**
     * Makes a key (under [KEY_LOCK]) and empties the Bluetooth files: only the old key could read them. The sign-in files stay: a renewal compares what is stored there.
     */
    private fun newKey(): SecretKey = keys.create().also {
        keysMade++
        listOf(BT_FILE, BT_BACKUP_FILE).forEach { app.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
    }

    /**
     * For values that can't be had again if the app is killed a moment later, both of these write to disk before
     * returning:
     * [vital] is the refresh token: the carmaker hands out a new one at every renewal and the old one dies at once.
     * It is tried again for a moment (not for the main thread), may make a missing key although other values are stored,
     * and at [signIn] may replace one that fails. A failed disk write keeps the new token in memory.
     * [strict] is for values the sender still has (a car's trip): a failed disk write throws and the old value stays.
     * Throws when the value can't be encrypted.
     * Returns false, storing nothing, when [onlyIf] no longer holds by the time of writing.
     */
    fun put(
        name: String, value: String?, prof: String = profile,
        vital: Boolean = false, strict: Boolean = false, signIn: Boolean = false, onlyIf: () -> Boolean = { true },
    ): Boolean {
        // Encrypted before the lock: a write that waits for the key store must not hold up reads.
        val own = if (large && value != null) ByteArray(32).also { SecureRandom().nextBytes(it) } else null
        val sealed = value?.let { encrypt(own?.let(::encode) ?: it, vital, signIn) }
        val out = sealed?.let {
            if (own == null) encode(it.first)
            else V1 + encode(it.first) + ":" + encode(seal(SecretKeySpec(own, "AES"), value!!))
        }
        val write = {
            synchronized(this) {
                if (!onlyIf()) false else {
                    // Its key was replaced while it waited: the car keeps its trip and sends it again.
                    if (strict && sealed != null && sealed.second != keysMade) throw IOException("not written")
                    val before = stored(name, prof)
                    val e = prefs.edit()
                    if (out == null) e.remove(k(name, prof)) else e.putString(k(name, prof), out)
                    if (!vital && !strict) e.apply()
                    else if (!e.commit() && strict) {
                        prefs.edit().putString(k(name, prof), before).apply() // a failed commit still changes the memory copy
                        throw IOException("not written")
                    }
                    true
                }
            }
        }
        // Only a strict write needs the key lock (no new key between check and write), and takes it before the instance
        // lock: waiting for the Keystore while holding that one would hold up reads.
        return if (strict) synchronized(KEY_LOCK) { write() } else write()
    }

    /** Removes [names] in one disk write; throws, and keeps them all, when it can't be written. */
    @Synchronized
    fun removeAll(names: Collection<String>, prof: String = profile) {
        val before = names.map { k(it, prof) }.associateWith { prefs.getString(it, null) }
        val e = prefs.edit()
        before.keys.forEach { e.remove(it) }
        if (e.commit()) return
        val undo = prefs.edit() // a failed commit still changes the memory copy
        before.forEach { (key, value) -> undo.putString(key, value) }
        undo.apply()
        throw IOException("not written")
    }

    /** Throws when the key store does not answer. One damaged value does not make it throw: that one is lost for good. */
    fun checkKey() { encrypt("", vital = false, signIn = false) }

    /** The names of the stored values. They are not encrypted, so this works when no value can be read. */
    fun names(): Set<String> = prefs.all.keys

    /** The value as it is on disk (encrypted): tells whether it was changed or removed meanwhile. */
    fun stored(name: String, prof: String = profile): String? = prefs.getString(k(name, prof), null)

    /** Like [get], but a value that is stored and can't be read just now is an error to try again later, not a null. */
    @Synchronized
    fun getOrThrow(name: String, prof: String = profile): String? = get(name, prof)
        ?: if (stored(name, prof) == null) null else throw IOException("The stored sign-in couldn't be read just now")

    @Synchronized
    fun get(name: String, prof: String = profile): String? {
        val raw = prefs.getString(k(name, prof), null) ?: return null
        return try {
            val key = keys.find() ?: return null
            if (!raw.startsWith(V1)) return open(key, raw)
            val (own, body) = raw.removePrefix(V1).split(':')
            open(SecretKeySpec(decode(open(key, own)), "AES"), body)
        } catch (e: Exception) {
            null
        }
    }

    @Synchronized
    fun clear() {
        // Only the active account's keys.
        val e = prefs.edit()
        prefs.all.keys.forEach { key ->
            val mine = if (profile.isEmpty()) !key.contains("@") else key.startsWith("$profile@")
            if (mine) e.remove(key)
        }
        e.apply()
    }
}

/** The two things [SecureStore] does with its key; tests stand in for the Android Keystore here. */
internal interface Keys {
    /** Null when there is no key; throws when the Keystore fails. */
    fun find(): SecretKey?
    /** Replaces a key that is there already. */
    fun create(): SecretKey
}

private object AndroidKeys : Keys {
    private const val ALIAS = "lionflow_master_key"
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    // getKey, not getEntry: since Android 12 getEntry also answers null when the Keystore merely fails.
    override fun find(): SecretKey? = store().getKey(ALIAS, null) as SecretKey?

    override fun create(): SecretKey {
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }
}

package no.lionflow.app.bluetooth

import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject

/** A value that is stored but can't be read right now. Not the same as missing: it must not be written over from that. */
class UnreadableException : java.io.IOException("stored value can't be read")

/** [get] throws [UnreadableException]; [put] throws when the value was not written. */
interface BtStorage {
    fun get(key: String): String?
    fun put(key: String, value: String?)
    fun keys(): Set<String>
    /** Deletes many at once: one disk write where the storage can. */
    fun delete(keys: Collection<String>) = keys.forEach { put(it, null) }
}

/** Default until the real encrypted storage is wired in. */
internal class MemoryBtStorage : BtStorage {
    private val map = HashMap<String, String>()
    override fun get(key: String) = map[key]
    override fun put(key: String, value: String?) { if (value == null) map.remove(key) else map[key] = value }
    override fun keys(): Set<String> = map.keys.toSet()
}

/** Reads for display show nothing when a value is unreadable; everything that writes from a read throws instead. */
class BtCarStore(private val storage: BtStorage) {
    private fun <T> shown(value: () -> T): T? = try { value() } catch (_: UnreadableException) { null }
    private fun read(key: String): String? = shown { storage.get(key) }
    /** The car, or null when there is none. Throws when it can't be read. */
    internal fun stored(vin: String): BtCar? = storage.get(CAR + vin)?.let(::parse)

    fun all(): List<BtCar> =
        storage.keys().filter { it.startsWith(CAR) }.sorted().mapNotNull { read(it)?.let(::parse) }

    /** The VINs of all cars, also of those whose record can't be read. */
    fun vins(): List<String> = storage.keys().filter { it.startsWith(CAR) }.map { it.removePrefix(CAR) }

    /** The VINs removed since the app started, so that work that runs meanwhile keeps nothing of them. */
    @Volatile var removed = listOf<String>()
        private set

    /** Also repairs a record that can't be read. The write throws when the key store is down. */
    fun add(car: BtCar) = storage.put(CAR + car.vin, toJson(car))

    @Synchronized fun remove(vin: String, rest: () -> Unit = {}) {
        // The car goes last: after a failed delete, here or in [rest], it is still listed and can be removed again.
        storage.put(TOKEN + vin, null)
        rest()
        storage.put(SNAP + vin, null)
        storage.put(SEEN + vin, null)
        storage.put(CAR + vin, null)
        removed = removed + vin
    }

    /** The car's permission token. A credential: deleted with the car and when its account signs out. */
    fun token(vin: String): String? = read(TOKEN + vin)
    fun saveToken(vin: String, json: String) = storage.put(TOKEN + vin, json)

    /** Saves only while the car exists and [allowed]; one step against [remove] and [forgetTokens]. */
    @Synchronized fun saveTokenIf(vin: String, json: String, allowed: () -> Boolean): Boolean {
        if (stored(vin) == null || !allowed()) return false
        saveToken(vin, json)
        return true
    }

    @Synchronized fun forgetTokens(profileId: String, customerId: String? = null) =
        all().filter { it.profileId == profileId || (customerId != null && it.customerId == customerId) }
            .forEach { car ->
                // Sign-out goes on: a token left behind is not used while signed out.
                runCatching { storage.put(TOKEN + car.vin, null) }.onFailure { CeaLog.add("token not deleted: ${CeaLog.error(it)}") }
            }

    fun get(vin: String): BtCar? = read(CAR + vin)?.let(::parse)
    fun isBluetooth(vin: String) = get(vin) != null

    fun visibleFor(customerId: String?, signedIn: Boolean): List<BtCar> =
        if (!signedIn || customerId == null) emptyList() else all().filter { it.customerId == customerId }

    fun lockedFor(customerId: String?, signedIn: Boolean): List<BtCar> =
        all() - visibleFor(customerId, signedIn).toSet()

    fun setFeatures(vin: String, features: Set<BtFeature>) {
        stored(vin)?.let { add(it.copy(features = features)) }
    }

    /** Counts the snapshot writes: whoever read the cars' trips can tell that they may have changed. */
    @Volatile var writes = 0
        private set

    fun saveSnapshot(vin: String, statusJson: String?, tripsJson: String?, atMillis: Long) {
        val o = JSONObject().put("at", atMillis)
        statusJson?.let { o.put("status", it) }
        tripsJson?.let { o.put("trips", it) }
        storage.put(SNAP + vin, o.toString())
        writes++
        CeaLog.add("snapshot saved, ${o.toString().length} bytes")
    }

    /**
     * Adds the car's [trips] to its snapshot; [trips] is empty when only the status is news. A trip that is already
     * stored is left as it is: the car sends its trips again, and another phone time zone would move them. A trip
     * that an older version took from a MyPeugeot export is not added a second time.
     * The status is replaced only when [atMillis] is newer than the stored one, and never by a repeated trip.
     * Returns the ids of the added trips, or null when nothing changed.
     */
    @Synchronized fun merge(vin: String, trips: List<JSONObject>, statusJson: String?, atMillis: Long?): Set<String>? {
        val old = storedSnapshot(vin) // throws rather than write over what it can't read
        val merged = LinkedHashMap<String, JSONObject>()
        old?.tripsJson?.let { j -> JSONArray(j).let { a -> (0 until a.length()).forEach { i -> a.getJSONObject(i).let { merged[it.optString("id")] = it } } } }
        val added = LinkedHashSet<String>()
        var changed = old == null
        var repeated = false
        for (t in trips) {
            val id = t.optString("id")
            val stored = merged[id]
            if (stored == null) {
                if (merged.values.any { sameTrip(it, t) }) continue
                added += id
            } else if (id.startsWith("cea-")) { repeated = true; continue }
            if (stored?.toString() != t.toString()) { merged[id] = t; changed = true }
        }
        val oldAt = old?.syncedAtMillis
        val newer = !repeated && atMillis != null && (oldAt == null || atMillis > oldAt)
        if (!changed && !newer) return null
        saveSnapshot(vin, if (newer) statusJson else old?.statusJson, JSONArray(merged.values.toList()).toString(), maxOf(oldAt ?: 0, atMillis ?: 0))
        return added
    }

    /** [merge] only while the car exists and [allowed]; one step against [remove]. */
    @Synchronized fun mergeIf(vin: String, trips: List<JSONObject>, statusJson: String?, atMillis: Long?, allowed: () -> Boolean): Set<String>? =
        if (stored(vin) == null || !allowed()) null else merge(vin, trips, statusJson, atMillis)

    /** A trip from the car and the same one in a snapshot that an older version filled from a MyPeugeot export. */
    private fun sameTrip(a: JSONObject, b: JSONObject): Boolean {
        val cea = if (a.optString("id").startsWith("cea-")) a else b
        val myp = if (cea === a) b else a
        if (!cea.optString("id").startsWith("cea-") || !myp.optString("id").startsWith("myp-")) return false
        fun start(t: JSONObject) = runCatching { Instant.parse(t.getString("startedAt")).toEpochMilli() }.getOrNull()
        return SameDrive.matches(cea.optString("id"), start(cea), cea.optDouble("distance"), start(myp), myp.optDouble("distance"))
    }

    /**
     * Phone time of the last car connection or received trip (also a repeated one); only while the car exists.
     * Best effort: a time that can't be written must not end the car's session.
     */
    @Synchronized fun markSeen(vin: String, atMillis: Long) {
        runCatching { if (get(vin) != null) storage.put(SEEN + vin, atMillis.toString()) }
    }
    fun seenAt(vin: String): Long? = read(SEEN + vin)?.toLongOrNull()

    fun snapshot(vin: String): BtSnapshot? = runCatching { storedSnapshot(vin) }.getOrNull()

    /** Null only when there is none. Throws when it is unreadable or corrupt. */
    fun storedSnapshot(vin: String): BtSnapshot? {
        val o = JSONObject(storage.get(SNAP + vin) ?: return null)
        return BtSnapshot(
            o.optString("status").ifEmpty { null }, o.optString("trips").ifEmpty { null },
            if (o.has("at")) o.getLong("at") else null,
        )
    }

    private fun toJson(c: BtCar) = JSONObject()
        .put("vin", c.vin).put("name", c.name).put("energy", c.energy.name)
        .put("address", c.deviceAddress).put("features", JSONArray(c.features.map { it.name }))
        .put("customerId", c.customerId ?: JSONObject.NULL).put("profileId", c.profileId)
        .put("brand", c.brand).put("country", c.country).toString()

    private fun parse(s: String): BtCar? = runCatching {
        val o = JSONObject(s)
        val f = o.getJSONArray("features")
        BtCar(
            o.getString("vin"), o.getString("name"), BtEnergy.valueOf(o.getString("energy")),
            o.getString("address"),
            (0 until f.length()).mapNotNull { i -> BtFeature.values().firstOrNull { it.name == f.getString(i) } }.toSet(),
            if (o.isNull("customerId")) null else o.getString("customerId"),
            o.getString("profileId"), o.getString("brand"), o.getString("country"),
        )
    }.getOrNull()

    private companion object { const val CAR = "car:"; const val SNAP = "snap:"; const val SEEN = "seen:"; const val TOKEN = "cea:" }
}

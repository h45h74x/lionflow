package no.lionflow.app.bluetooth

import java.time.Instant
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject

interface BtStorage {
    fun get(key: String): String?
    fun put(key: String, value: String?)
    fun keys(): Set<String>
}

/** Default until the real encrypted storage is wired in. */
internal class MemoryBtStorage : BtStorage {
    private val map = HashMap<String, String>()
    override fun get(key: String) = map[key]
    override fun put(key: String, value: String?) { if (value == null) map.remove(key) else map[key] = value }
    override fun keys(): Set<String> = map.keys.toSet()
}

// Known limit: a corrupt `_keys` index in SecureStore reads as empty (get() returns null on a
// decrypt error), so the cars look gone. Accepted for now.
class BtCarStore(private val storage: BtStorage) {
    fun all(): List<BtCar> =
        storage.keys().filter { it.startsWith(CAR) }.sorted().mapNotNull { storage.get(it)?.let(::parse) }

    fun add(car: BtCar) = storage.put(CAR + car.vin, toJson(car))

    @Synchronized fun remove(vin: String) {
        storage.put(CAR + vin, null)
        storage.put(SNAP + vin, null)
        storage.put(SEEN + vin, null)
        storage.put(TOKEN + vin, null)
    }

    /** The car's permission token. A credential: deleted with the car and when its account signs out. */
    fun token(vin: String): String? = storage.get(TOKEN + vin)
    fun saveToken(vin: String, json: String) = storage.put(TOKEN + vin, json)

    /** Saves only while the car exists and [allowed]; one step against [remove] and [forgetTokens]. */
    @Synchronized fun saveTokenIf(vin: String, json: String, allowed: () -> Boolean): Boolean {
        if (get(vin) == null || !allowed()) return false
        saveToken(vin, json)
        return true
    }

    @Synchronized fun forgetTokens(profileId: String, customerId: String? = null) =
        all().filter { it.profileId == profileId || (customerId != null && it.customerId == customerId) }
            .forEach { storage.put(TOKEN + it.vin, null) }

    fun get(vin: String): BtCar? = storage.get(CAR + vin)?.let(::parse)
    fun isBluetooth(vin: String) = get(vin) != null

    fun visibleFor(customerId: String?, signedIn: Boolean): List<BtCar> =
        if (!signedIn || customerId == null) emptyList() else all().filter { it.customerId == customerId }

    fun lockedFor(customerId: String?, signedIn: Boolean): List<BtCar> =
        all() - visibleFor(customerId, signedIn).toSet()

    fun setFeatures(vin: String, features: Set<BtFeature>) {
        get(vin)?.let { add(it.copy(features = features)) }
    }

    fun saveSnapshot(vin: String, statusJson: String?, tripsJson: String?, atMillis: Long) {
        val o = JSONObject().put("at", atMillis)
        statusJson?.let { o.put("status", it) }
        tripsJson?.let { o.put("trips", it) }
        storage.put(SNAP + vin, o.toString())
        CeaLog.add("snapshot saved, ${o.toString().length} bytes")
    }

    /**
     * Adds [trips] to the snapshot, for the import and the car. A trip with a stored id replaces it, except a car
     * trip: the car repeats it at each connect, and another phone time zone would move it. A trip that is stored
     * under the other source's id is skipped. The status is replaced only when [atMillis] is newer, and never by a
     * repeated car trip.
     * Returns the ids of the added trips, or null when nothing changed.
     */
    @Synchronized fun merge(vin: String, trips: List<JSONObject>, statusJson: String?, atMillis: Long?): Set<String>? {
        val old = snapshot(vin)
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
        if (get(vin) == null || !allowed()) null else merge(vin, trips, statusJson, atMillis)

    /** A trip from the car and the same one from a MyPeugeot import. It is unknown whether the import has the car's false Z. */
    private fun sameTrip(a: JSONObject, b: JSONObject): Boolean {
        val cea = if (a.optString("id").startsWith("cea-")) a else b
        val myp = if (cea === a) b else a
        if (!cea.optString("id").startsWith("cea-") || !myp.optString("id").startsWith("myp-")) return false
        if (abs(cea.optDouble("distance") - myp.optDouble("distance")) > 0.2 + 1e-6) return false
        fun start(t: JSONObject) = runCatching { Instant.parse(t.getString("startedAt")).epochSecond }.getOrNull()
        val at = start(myp) ?: return false
        return listOfNotNull(start(cea), cea.optString("id").substringAfterLast('-').toLongOrNull()).any { abs(it - at) <= 1 }
    }

    /** Phone time of the last car connection or received trip (also a repeated one); only while the car exists. */
    @Synchronized fun markSeen(vin: String, atMillis: Long) { if (get(vin) != null) storage.put(SEEN + vin, atMillis.toString()) }
    fun seenAt(vin: String): Long? = storage.get(SEEN + vin)?.toLongOrNull()

    fun snapshot(vin: String): BtSnapshot? {
        val o = runCatching { JSONObject(storage.get(SNAP + vin) ?: return null) }.getOrNull() ?: return null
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

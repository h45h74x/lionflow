package no.lionflow.app.bluetooth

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
    }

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

    private companion object { const val CAR = "car:"; const val SNAP = "snap:"; const val TOKEN = "cea:" }
}

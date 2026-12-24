package no.lionflow.app.bluetooth

import no.lionflow.app.model.VehicleStatus
import no.lionflow.app.ui.Caps
import org.json.JSONArray
import org.json.JSONObject

interface CarSource {
    fun statusJson(vin: String): JSONObject       // snapshot status, or the blank status for the car's energy type
    fun tripsJson(vin: String): List<JSONObject>  // server trip JSON format; empty if Trips is off
    fun features(vin: String): Set<BtFeature>
    fun lastSync(vin: String): Long?               // null = never
    val car: BtCar
}

/** The one place that turns a source's status JSON into a VehicleStatus. */
fun CarSource.status(parse: (JSONObject) -> VehicleStatus): VehicleStatus = parse(statusJson(car.vin))

object CarSources {
    private var store: BtCarStore? = null
    private var selectedVin: () -> String? = { null }
    private var customerId: () -> String? = { null }
    private var signedIn: () -> Boolean = { false }
    private var blank: (BtCar) -> JSONObject = { JSONObject() }
    private val empty by lazy { BtCarStore(MemoryBtStorage()) }

    fun init(
        store: BtCarStore, selectedVin: () -> String?, customerId: () -> String?, signedIn: () -> Boolean,
        blank: (BtCar) -> JSONObject,
    ) {
        this.store = store; this.selectedVin = selectedVin; this.customerId = customerId
        this.signedIn = signedIn; this.blank = blank
        Caps.limits = { selected()?.car?.let(BtCaps::limits) } // HOOK: a selected Bluetooth car limits the app
    }

    fun store(): BtCarStore = store ?: empty

    fun forVin(vin: String?): CarSource? {
        val s = store ?: return null
        val c = vin?.let { v -> s.visibleFor(customerId(), signedIn()).firstOrNull { it.vin == v } } ?: return null
        return Source(s, c)
    }

    /** True for a visible Bluetooth car: no server call may be made for it. */
    fun isBluetooth(vin: String?): Boolean = forVin(vin) != null

    fun selected(): CarSource? = forVin(selectedVin())

    internal fun reset() {
        store = null; selectedVin = { null }; customerId = { null }; signedIn = { false }; blank = { JSONObject() }
        Caps.limits = { null }
    }

    private class Source(val s: BtCarStore, override val car: BtCar) : CarSource {
        override fun statusJson(vin: String): JSONObject =
            s.snapshot(vin)?.statusJson?.let { runCatching { JSONObject(it) }.getOrNull() } ?: blank(car)

        override fun tripsJson(vin: String): List<JSONObject> {
            if (BtFeature.Trips !in features(vin)) return emptyList()
            val a = s.snapshot(vin)?.tripsJson?.let { runCatching { JSONArray(it) }.getOrNull() } ?: return emptyList()
            return (0 until a.length()).mapNotNull { a.optJSONObject(it) }
        }

        override fun features(vin: String) = s.get(vin)?.features ?: emptySet()
        override fun lastSync(vin: String) = listOfNotNull(s.snapshot(vin)?.syncedAtMillis, s.seenAt(vin)).maxOrNull()
    }
}

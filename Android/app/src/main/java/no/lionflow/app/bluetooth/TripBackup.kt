package no.lionflow.app.bluetooth

import java.time.Instant
import java.util.Base64
import org.json.JSONObject

/**
 * Interim raw copy of every trip read from the car, written before the trip is acknowledged (AckTrip makes the car
 * forget it). Append-only: nothing is ever removed or pruned.
 *
 * @deprecated Obsolete on arrival. LionFlow's own trip store is the owner of the data.
 * shortcut: interim raw copy of every acked trip until the ack path is proven; remove this class, its storage file
 * ([SecureBtStorage] file "lf_bluetooth_trip_backup") and the [CeaSession] backup hook once acked trips are seen to
 * arrive reliably in the store over several weeks of real drives. Not read by anything: it is for manual recovery.
 */
class TripBackup(private val storage: BtStorage, private val now: () -> Long = System::currentTimeMillis) {
    /** Stores the trip as received (a base64 copy of its JSON). Throws when it could not be written: do not acknowledge then. */
    @Synchronized
    fun save(vin: String, trip: JSONObject) {
        val at = now()
        val number = trip.opt("CEA.SmartApps.TripNumber")?.toString() ?: "unknown"
        val key = "trip|$vin|$number|$at"
        val entry = JSONObject().put("vin", vin).put("tripNumber", number).put("receivedAt", Instant.ofEpochMilli(at).toString())
            .put("raw", Base64.getEncoder().encodeToString(trip.toString().toByteArray(Charsets.UTF_8)))
        storage.put(key, entry.toString())
        check(storage.get(key) != null) { "backup not readable after writing" }
    }

    companion object {
        const val FILE = no.lionflow.app.data.SecureStore.BT_BACKUP_FILE
    }
}

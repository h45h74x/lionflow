package no.lionflow.app.bluetooth

import android.content.Context
import java.io.File
import java.io.IOException
import no.lionflow.app.LionFlowApp
import no.lionflow.app.api.StellantisApi
import no.lionflow.app.data.TripHistory
import no.lionflow.app.model.TripEdits
import no.lionflow.app.model.TripTags
import org.json.JSONArray
import org.json.JSONObject

/** [delete] throws when a delete fails and can be run again. [mayRemain]: something of the car's could not be read. */
class CarErasure(val mayRemain: Boolean, val delete: () -> Unit)

/** What a removal needs that only the key store can tell. [failed] names the values that could not be read. */
private class Secured(
    val online: List<String>, val damagedList: Boolean, val selectedBy: List<String>, val carTrips: List<String>, val failed: Set<String>,
)

private fun readSecured(app: LionFlowApp, store: BtCarStore, backup: TripBackup, accounts: List<String>, vin: String): Secured {
    val failed = HashSet<String>()
    fun <T> attempt(name: String, read: () -> T): T? =
        runCatching(read).onFailure { failed += name; CeaLog.add("removed car: not read, ${CeaLog.error(it)}") }.getOrNull()
    val lists = accounts.map { id -> attempt("vehicles@$id") { app.api.cachedVehiclesOf(id, orThrow = true) } }
    val selectedBy = accounts.filter { id -> attempt("selected@$id") { app.secure.getOrThrow(StellantisApi.K_SELECTED, id) } == vin }
    // shortcut: the raw copies are decrypted on the main thread, only when the snapshot is damaged.
    val carTrips = attempt("snapshot") { tripIds(store.storedSnapshot(vin)?.tripsJson) } ?: backup.tripIds(vin) { failed += it }
    return Secured(lists.flatMap { it.orEmpty() }.map { it.vin }, null in lists, selectedBy, carTrips, failed)
}

/**
 * What the app keeps for a Bluetooth car outside the car's own store. Call it before anything is deleted: it reads all
 * that the removal needs, and [CarErasure.delete] asks the key store for nothing. Recorded routes and the phone's
 * parking spot name no car, so they stay. Throws when the key store does not answer: nothing can be judged then.
 */
fun carErasure(app: LionFlowApp, tags: TripTags, vin: String): CarErasure {
    val store = CarSources.store()
    val backup = TripBackup(SecureBtStorage(app, TripBackup.FILE))
    val accounts = app.settings.accounts().map { it.id } + ""
    var secured = readSecured(app, store, backup, accounts, vin)
    if (secured.failed.isNotEmpty()) {
        // Only a value that fails twice, with the key store answering, is damaged for good.
        app.secure.checkKey()
        val again = readSecured(app, store, backup, accounts, vin)
        if (!secured.failed.containsAll(again.failed)) throw IOException("the key store is not steady")
        secured = again
    }
    // An online car with this VIN keeps what the two share. A damaged vehicle list may name it.
    val online = secured.online
    val known = online.any { it.equals(vin, true) }
    val shared = known || secured.damagedList
    var unread = secured.failed.isNotEmpty()
    fun ids(read: () -> List<String>): List<String> =
        runCatching(read).onFailure { unread = true; CeaLog.add("removed car: trip ids not read, ${CeaLog.error(it)}") }.getOrDefault(emptyList())
    val own = if (shared) secured.carTrips.filter { it.startsWith("cea-") } else
        secured.carTrips + ids { TripHistory.ids(app, vin) } +
            ids { tripIds(app.getSharedPreferences("charge_samples", Context.MODE_PRIVATE).getString("ctTrips_$vin", null)) }
    // Imports that can't be read can't be judged: they stay, and the car goes all the same.
    val imports = if (shared) null else runCatching { importsOf(app, store, online, vin) }
        .onFailure { CeaLog.add("removed car: its imports were left, ${CeaLog.error(it)}") }.getOrNull()
    fun flush() { if (!app.settings.flush()) throw IOException("not deleted") }

    return CarErasure(unread || (shared && !known)) {
        // The notes go first: what they are filed under must still be there if this stops part way.
        val gone = (own + imports?.ids.orEmpty()).toSet()
        val edits = TripEdits(app.settings.tripEditsJson)
        if (gone.any { it in edits.deleted || it in edits.edits }) {
            edits.deleted -= gone; gone.forEach { edits.edits.remove(it) }
            app.settings.tripEditsJson = edits.toJson()
        }
        tags.forget(gone)
        flush()
        imports?.kept?.let { app.settings.importedTripsJson = it; flush() }
        if (!shared) deleteFiles(app, vin, secured.selectedBy)
        backup.delete(vin)
    }
}

private fun tripIds(json: String?): List<String> =
    JSONArray(json ?: "[]").let { a -> (0 until a.length()).map { a.getJSONObject(it).optString("id") } }

/** Name, photo, charge log, reports, saved trips and last status: everything filed under the VIN. */
private fun deleteFiles(app: LionFlowApp, vin: String, selectedBy: List<String>) {
    fun prefs(name: String) = app.getSharedPreferences(name, Context.MODE_PRIVATE)
    fun delete(f: File) { if (f.exists() && !f.delete()) throw IOException("not deleted") }
    val settings = prefs("lf_settings")
    // The photo from before each car had its own.
    val legacy = settings.getString("photoOwner", null) == vin
    val photos = listOfNotNull(settings.getString("photo_$vin", null), settings.getString("photo", null).takeIf { legacy })
    photos.forEach { delete(File(it.substringBefore('?'))) }
    delete(File(app.filesDir, "car_photo_$vin.jpg"))
    delete(File(app.filesDir, "last_status_" + vin.filter { it.isLetterOrDigit() } + ".json"))
    TripHistory.delete(app, vin)
    for (name in listOf("lf_settings", "charge_log", "charge_samples")) {
        val p = prefs(name)
        val e = p.edit()
        p.all.keys.filter { it.endsWith("_$vin") }.forEach { e.remove(it) }
        if (legacy && name == "lf_settings") e.remove("photo").remove("photoOwner")
        if (!e.commit()) throw IOException("not deleted")
    }
    selectedBy.forEach { app.secure.put(StellantisApi.K_SELECTED, null, it) }
}

/** The car's imports: [ids] also has those only the deletions still hold; [kept] is what to store, null: unchanged. */
private class Imports(val ids: List<String>, val kept: String?)

private fun importsOf(app: LionFlowApp, store: BtCarStore, online: List<String>, vin: String): Imports? {
    fun last6(v: String) = v.takeLast(6).lowercase()
    // Another car with the same last six characters shows these imports too: then they stay.
    if ((online + (store.vins() - vin)).any { last6(it) == last6(vin) }) return null
    val prefix = "myp-${last6(vin)}-"
    val arr = JSONArray(app.settings.importedTripsJson)
    val (gone, kept) = (0 until arr.length()).mapNotNull<Int, JSONObject> { arr.optJSONObject(it) }
        .partition { it.optString("id").startsWith(prefix, ignoreCase = true) }
    val ids = gone.map { it.optString("id") } + TripEdits(app.settings.tripEditsJson).deleted.filter { it.startsWith(prefix, ignoreCase = true) }
    return Imports(ids, if (gone.isEmpty()) null else JSONArray(kept).toString())
}

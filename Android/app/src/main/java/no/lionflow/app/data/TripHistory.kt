package no.lionflow.app.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Peugeot's server only keeps about the last two months of trips. When the user turns on "Keep trip history on this
 * phone", every trip LionFlow downloads is also saved here, exactly as the server sent it, one file per car. Next time
 * the saved trips are added to what the server still has, so the history grows instead of falling off after two months.
 * The files live in the app's own storage, so they are part of LionFlow's backup.
 */
object TripHistory {
    private fun dir(ctx: Context) = File(ctx.filesDir, "trip-history")
    private fun file(ctx: Context, vin: String) = File(dir(ctx), vin.filter { it.isLetterOrDigit() }.ifEmpty { "car" } + ".json")

    /** The saved trips for this car, plus [fresh] from the server (the server's copy wins), saved back and returned. */
    @Synchronized
    fun merge(ctx: Context, vin: String, fresh: List<JSONObject>): List<JSONObject> {
        val f = file(ctx, vin)
        val all = mergeRaw(read(f), fresh)
        try {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(JSONArray(all).toString())
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        } catch (e: Exception) { android.util.Log.w("TripHistory", "couldn't save", e) }
        return all
    }

    /** How many trips are saved, all cars together. */
    fun count(ctx: Context): Int = dir(ctx).listFiles()?.filter { it.name.endsWith(".json") }?.sumOf { read(it).size } ?: 0

    /** Throws when the saved file can't be read. */
    fun ids(ctx: Context, vin: String): List<String> = file(ctx, vin).let { f ->
        if (!f.exists()) emptyList() else JSONArray(f.readText()).let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it)?.optString("id") } }
    }

    fun delete(ctx: Context, vin: String) = file(ctx, vin).let { f ->
        if (f.exists() && !f.delete()) throw java.io.IOException("not deleted")
    }

    fun clear(ctx: Context) { dir(ctx).deleteRecursively() }

    private fun read(f: File): List<JSONObject> = try {
        if (!f.exists()) emptyList() else JSONArray(f.readText()).let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } }
    } catch (e: Exception) { android.util.Log.w("TripHistory", "couldn't read ${f.name}", e); emptyList() }

    /** Saved and fresh trips by id; a fresh copy replaces a saved one. Trips without an id aren't kept. */
    fun mergeRaw(saved: List<JSONObject>, fresh: List<JSONObject>): List<JSONObject> {
        val byId = LinkedHashMap<String, JSONObject>()
        for (t in saved) t.optString("id").takeIf { it.isNotBlank() }?.let { byId[it] = t }
        for (t in fresh) t.optString("id").takeIf { it.isNotBlank() }?.let { byId[it] = t }
        return byId.values.toList()
    }
}

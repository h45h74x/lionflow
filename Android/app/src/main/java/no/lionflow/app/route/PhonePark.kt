package no.lionflow.app.route

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Where the phone was when a drive ended (the phone left the car's Bluetooth). Some cars never send their position
 * (seen on Vauxhall/Opel); the official app then shows where the phone was at the end of the drive, and so does
 * LionFlow: the car's own position always wins when there is one.
 */
object PhonePark {
    private const val PREFS = "phone_park"

    fun save(ctx: Context, lat: Double, lon: Double, at: Long) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("lat", lat.toString()).putString("lon", lon.toString()).putLong("at", at).apply()
    }

    /** The position as the server writes one (GeoJSON), or null when there is none. */
    fun asLastPosition(ctx: Context): JSONObject? {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val lat = p.getString("lat", null)?.toDoubleOrNull() ?: return null
        val lon = p.getString("lon", null)?.toDoubleOrNull() ?: return null
        val at = p.getLong("at", 0L)
        val iso = java.time.Instant.ofEpochMilli(at).toString()
        return JSONObject()
            .put("type", "Feature")
            .put("geometry", JSONObject().put("type", "Point").put("coordinates", JSONArray().put(lon).put(lat).put(0)))
            .put("properties", JSONObject().put("updatedAt", iso).put("source", "phone"))
    }
}

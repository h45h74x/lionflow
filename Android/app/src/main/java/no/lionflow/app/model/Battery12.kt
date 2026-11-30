package no.lionflow.app.model

import android.content.Context
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToInt

/**
 * The 12 V battery as the car shares it: volts on most cars, a level (%) on some.
 *
 * Every wake-up uses a little of this battery, and a car that sits for days can drain it far enough that it won't
 * start. So the app's own wake-ups (on open, in the background, before a command) are skipped while the last reading
 * is low. What the user asks for directly (a command, the refresh button) still goes through.
 */
object Battery12 {
    /** Below this a parked car's 12 V battery is getting weak; waking it again only makes it worse. */
    const val LOW_VOLTS = 12.0
    const val LOW_PERCENT = 40.0

    private const val PREFS = "lf_battery12"
    @Volatile private var last: Double? = null
    @Volatile private var loaded = false

    /** The reading in a status, or null when the car doesn't share it. */
    fun reading(raw: JSONObject): Double? {
        val b = raw.optJSONObject("battery") ?: return null
        if (!b.has("voltage") || b.isNull("voltage")) return null
        val v = b.optDouble("voltage")
        return if (v.isNaN()) null else v
    }

    fun label(v: Double): String = if (v > 30) "${v.roundToInt()} %" else String.format(Locale.US, "%.1f V", v)

    /** Values under 5 V (or 0 %) are "no reading" on some cars, not a flat battery. */
    fun isLow(v: Double): Boolean = if (v > 30) v < LOW_PERCENT else v >= 5 && v < LOW_VOLTS

    /** Remembers the newest reading, also across restarts (the background wake-up starts without a status). */
    fun note(ctx: Context, raw: JSONObject) {
        val v = reading(raw) ?: return
        if (!v.isFinite() || v <= 0) return
        last = v; loaded = true
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putFloat("v", v.toFloat()).apply()
    }

    /** The last reading when it is low, else null. */
    fun lowNow(ctx: Context): Double? {
        if (!loaded) {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (p.contains("v")) last = p.getFloat("v", 0f).toDouble()
            loaded = true
        }
        return last?.takeIf { isLow(it) }
    }
}

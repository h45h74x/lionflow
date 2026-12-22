package no.lionflow.app.model

import java.util.Locale

/** Display only: fuel amounts stay in litres and stored economy stays in L/100 km. */
object FuelEconomy {
    private const val IMPERIAL_MPG_FACTOR = 282.4809363

    fun unit(preference: String): String = if (preference == "mpg") "MPG" else "l/100 km"

    fun value(lPer100: Double, preference: String): Double? {
        if (!lPer100.isFinite() || lPer100 < 0) return null
        return if (preference == "mpg") {
            if (lPer100 == 0.0) null else IMPERIAL_MPG_FACTOR / lPer100
        } else lPer100
    }

    fun number(lPer100: Double, preference: String): String =
        value(lPer100, preference)?.let { String.format(Locale.US, "%.1f", it) } ?: "—"

    fun format(lPer100: Double, preference: String): String = number(lPer100, preference) + " " + unit(preference)
}

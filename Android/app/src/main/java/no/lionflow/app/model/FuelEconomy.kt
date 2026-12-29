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

/**
 * Display only: electric consumption stays in kWh/100 km. The display unit is "km" (kWh/100 km), "kmkwh" (km/kWh)
 * or "mi" (mi/kWh, always with miles as the distance unit). [mode] picks it from the settings.
 */
object EnergyEconomy {
    private const val KM_PER_MILE = 1.609344

    /** The display unit: miles always show mi/kWh; with km, "perkwh" shows km/kWh and anything else kWh/100 km. */
    fun mode(distanceUnit: String, energyEconomyUnit: String): String =
        if (distanceUnit == "mi") "mi" else if (energyEconomyUnit == "perkwh") "kmkwh" else "km"

    fun unit(u: String): String = when (u) { "mi" -> "mi/kWh"; "kmkwh" -> "km/kWh"; else -> "kWh/100 km" }

    fun value(kwhPer100: Double, u: String): Double? {
        if (!kwhPer100.isFinite() || kwhPer100 < 0) return null
        return when (u) {
            "mi" -> if (kwhPer100 == 0.0) null else 100 / kwhPer100 / KM_PER_MILE
            "kmkwh" -> if (kwhPer100 == 0.0) null else 100 / kwhPer100
            else -> kwhPer100
        }
    }

    fun number(kwhPer100: Double, u: String): String =
        value(kwhPer100, u)?.let { String.format(Locale.US, "%.1f", it) } ?: "—"

    /** "17.2 kWh/100 km", "5.8 km/kWh" or "3.6 mi/kWh". */
    fun format(kwhPer100: Double, u: String): String = number(kwhPer100, u) + " " + unit(u)

    /** "17.2 kWh/100" (short, as in the trip list), "5.8 km/kWh" or "3.6 mi/kWh". */
    fun short(kwhPer100: Double, u: String): String =
        number(kwhPer100, u) + if (u == "km") " kWh/100" else " " + unit(u)
}

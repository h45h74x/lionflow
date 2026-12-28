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

/** Display only: electric consumption stays in kWh/100 km. With miles as the distance unit it is shown as mi/kWh. */
object EnergyEconomy {
    private const val KM_PER_MILE = 1.609344

    fun unit(distanceUnit: String): String = if (distanceUnit == "mi") "mi/kWh" else "kWh/100 km"

    fun value(kwhPer100: Double, distanceUnit: String): Double? {
        if (!kwhPer100.isFinite() || kwhPer100 < 0) return null
        return if (distanceUnit == "mi") {
            if (kwhPer100 == 0.0) null else 100 / kwhPer100 / KM_PER_MILE
        } else kwhPer100
    }

    fun number(kwhPer100: Double, distanceUnit: String): String =
        value(kwhPer100, distanceUnit)?.let { String.format(Locale.US, "%.1f", it) } ?: "—"

    /** "17.2 kWh/100" (short, as in the trip list) or "3.6 mi/kWh". */
    fun short(kwhPer100: Double, distanceUnit: String): String =
        number(kwhPer100, distanceUnit) + if (distanceUnit == "mi") " mi/kWh" else " kWh/100"
}

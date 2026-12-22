package no.lionflow.app.model

/**
 * The car's mobile signal, as it sends it with its position (lastPosition › properties › signalQuality).
 *
 * Stellantis doesn't document the scale. The values seen (7 on a car another app calls "bad", 9 on a car parked
 * indoors) fit the usual modem scale (CSQ): 0 to 31, where 99 means unknown. It is read the way phones do it,
 * as 0 to 5 bars: below 10 is weak, 10–14 moderate, 15–19 good, 20–24 very good, 25 and up excellent.
 */
object Signal {
    /** 0 to 5 bars, or null when the car gave no value (or 99, unknown). */
    fun bars(quality: Int?): Int? = when (quality) {
        null -> null
        0 -> 0
        in 1..9 -> 1
        in 10..14 -> 2
        in 15..19 -> 3
        in 20..24 -> 4
        in 25..31 -> 5
        else -> null
    }

    /** The bars in a word (English; the screens translate it). */
    fun word(bars: Int): String = when (bars) {
        0 -> "No signal"
        1 -> "Weak"
        2 -> "Moderate"
        3 -> "Good"
        4 -> "Very good"
        else -> "Excellent"
    }
}

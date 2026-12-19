package no.lionflow.app.model

/**
 * How recent the car's last report to the carmaker's server is, shown as a coloured dot next to "Updated …".
 * The same rules are in iOS/Core/CarLink.swift.
 */
object CarLink {
    enum class Level { Fresh, Old, Lost }

    /** Null when there is nothing to say (no report yet, or the carmaker sends no live data for this model). */
    fun level(updatedAt: Long?, now: Long, moving: Boolean, unreachable: Boolean, statusMissing: Boolean): Level? {
        if (statusMissing) return null
        if (unreachable) return Level.Lost
        val at = updatedAt?.takeIf { it > 0 } ?: return null
        val age = now - at
        return when {
            moving || age < HOUR -> Level.Fresh
            age < DAY -> Level.Old
            else -> Level.Lost
        }
    }

    fun label(l: Level): String = when (l) {
        Level.Fresh -> "Car connection: up to date"
        Level.Old -> "Car connection: last data over an hour old"
        Level.Lost -> "Car connection: no recent data"
    }

    private const val HOUR = 3_600_000L
    private const val DAY = 24 * HOUR
}

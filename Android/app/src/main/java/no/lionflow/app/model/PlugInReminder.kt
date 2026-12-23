package no.lionflow.app.model

/**
 * "Plug-in reminder": at a time the user picks (e.g. 21:30), a notification if the car isn't plugged in and the
 * battery is below a level. The phone can't check at the exact minute, so a check up to [WINDOW_MIN] minutes after
 * that time still counts, and only once for each day.
 */
object PlugInReminder {
    const val WINDOW_MIN = 180

    /**
     * The day (days since 1970, local) whose reminder is due at [nowMin] minutes after midnight on [today], or null
     * when it is not the time for one or it was already sent ([lastDay]). A time just before midnight is still
     * due shortly after midnight, as that day's reminder.
     */
    fun dueDay(nowMin: Int, today: Long, at: Int, lastDay: Long?): Long? {
        val since = ((nowMin - at) % 1440 + 1440) % 1440
        if (since > WINDOW_MIN) return null
        val day = if (nowMin >= at) today else today - 1
        return if (lastDay == day) null else day
    }

    /** True when the car should be plugged in: an electric or plug-in car, not plugged in, below [belowPct]. */
    fun needsPlugging(energyType: String?, plugged: Boolean, batteryPct: Double?, belowPct: Int): Boolean =
        energyType != "Fuel" && !plugged && batteryPct != null && batteryPct < belowPct
}

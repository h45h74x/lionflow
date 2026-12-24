package no.lionflow.app.model

/**
 * LionFlow's own charging times ("only charge between"): one or two windows, each from a start to an end time in
 * minutes after midnight. A window may run over midnight; a window that starts and ends at the same time is all day.
 * The car itself only knows one scheduled start, so LionFlow sets it to the start of the next window each time it
 * stops charging at the end of one.
 */
object ChargeTimes {
    /** [days]: [EVERY_DAY], [WEEKDAYS] (Monday to Friday) or [WEEKENDS]. A window belongs to the day it starts on. */
    data class Window(val from: Int, val to: Int, val days: Int = EVERY_DAY)

    const val EVERY_DAY = 0
    const val WEEKDAYS = 1
    const val WEEKENDS = 2

    /** True when a window with [days] is used on [dow] (1 = Monday … 7 = Sunday). */
    fun onDay(days: Int, dow: Int): Boolean = when (days) {
        WEEKDAYS -> dow in 1..5
        WEEKENDS -> dow >= 6
        else -> true
    }

    private fun shift(dow: Int, by: Int): Int = ((dow - 1 + by) % 7 + 7) % 7 + 1

    /** True when [min] on day [dow] (1 = Monday … 7 = Sunday) is inside [w], counting the days it is used on. */
    fun inside(min: Int, dow: Int, w: Window): Boolean = when {
        w.days == EVERY_DAY -> inside(min, w.from, w.to)
        w.from == w.to -> onDay(w.days, dow)
        w.from < w.to -> onDay(w.days, dow) && min in w.from until w.to
        else -> (min >= w.from && onDay(w.days, dow)) || (min < w.to && onDay(w.days, shift(dow, -1)))
    }

    fun inside(min: Int, dow: Int, windows: List<Window>): Boolean = windows.any { inside(min, dow, it) }

    /** Minutes from [min] on day [dow] until [w] next opens on a day it is used on (1..8 days' worth). */
    fun minutesUntilStart(min: Int, dow: Int, w: Window): Int {
        val first = minutesUntil(min, w.from)
        for (k in 0..7) {
            val d = first + k * 1440
            if (onDay(w.days, shift(dow, (min + d) / 1440))) return d
        }
        return first
    }

    /** The start of the window that opens next after [min] on day [dow], counting the days each one is used on. */
    fun nextStart(min: Int, dow: Int, windows: List<Window>): Int =
        windows.minByOrNull { minutesUntilStart(min, dow, it) }?.from ?: 0

    /** As [currentOrNext], counting the days each window is used on. */
    fun currentOrNext(min: Int, dow: Int, windows: List<Window>): Window? =
        windows.filter { inside(min, dow, it) }.maxByOrNull { if (it.from == it.to) 1440 else minutesUntil(min, it.to) }
            ?: windows.minByOrNull { minutesUntilStart(min, dow, it) }

    /** True when [min] (minutes after midnight) is inside the window. */
    fun inside(min: Int, from: Int, to: Int): Boolean = when {
        from == to -> true
        from < to -> min in from until to
        else -> min >= from || min < to
    }

    fun inside(min: Int, windows: List<Window>): Boolean = windows.any { inside(min, it.from, it.to) }

    /** Minutes from [min] until [target], 1..1440 (a time that is now counts as tomorrow's). */
    fun minutesUntil(min: Int, target: Int): Int {
        val d = ((target - min) % 1440 + 1440) % 1440
        return if (d == 0) 1440 else d
    }

    /** The start of the window that opens next after [min] (minutes after midnight). */
    fun nextStart(min: Int, windows: List<Window>): Int =
        windows.minByOrNull { minutesUntil(min, it.from) }?.from ?: 0

    /** The window [min] is inside (the one that ends last when two overlap), else the one that opens next. */
    fun currentOrNext(min: Int, windows: List<Window>): Window? =
        windows.filter { inside(min, it.from, it.to) }.maxByOrNull { if (it.from == it.to) 1440 else minutesUntil(min, it.to) }
            ?: windows.minByOrNull { minutesUntil(min, it.from) }
}

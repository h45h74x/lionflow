package no.lionflow.app.model

/**
 * LionFlow's own charging times ("only charge between"): one or two windows, each from a start to an end time in
 * minutes after midnight. A window may run over midnight; a window that starts and ends at the same time is all day.
 * The car itself only knows one scheduled start, so LionFlow sets it to the start of the next window each time it
 * stops charging at the end of one.
 */
object ChargeTimes {
    data class Window(val from: Int, val to: Int)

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

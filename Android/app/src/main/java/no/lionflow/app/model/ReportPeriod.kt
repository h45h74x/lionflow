package no.lionflow.app.model

import java.util.Calendar
import java.util.TimeZone

/** The span of time the reports cover: everything, a set period, or two dates the user picks. */
object ReportPeriod {
    const val ALL = "all"
    const val LAST_30 = "30d"
    const val THIS_MONTH = "month"
    const val LAST_MONTH = "lastMonth"
    const val THIS_YEAR = "year"
    const val LAST_YEAR = "lastYear"
    const val CUSTOM = "custom"

    /** The choices in the order they are offered, with their (translatable) names. */
    val choices = listOf(
        ALL to "All", LAST_30 to "Last 30 days", THIS_MONTH to "This month", LAST_MONTH to "Last month",
        THIS_YEAR to "This year", LAST_YEAR to "Last year", CUSTOM to "Pick dates",
    )

    private const val DAY = 86_400_000L

    /**
     * The span as [from, until) in millis, or null for everything. For [CUSTOM] it runs from the start of [from]'s
     * day to the end of [to]'s day (null when either is missing or they are the wrong way round).
     */
    fun range(kind: String, now: Long, from: Long? = null, to: Long? = null, zone: TimeZone = TimeZone.getDefault()): Pair<Long, Long>? {
        fun cal(t: Long) = Calendar.getInstance(zone).apply { timeInMillis = t }
        fun startOfDay(t: Long) = cal(t).apply { set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }
        fun startOfMonth(t: Long, back: Int = 0) = startOfDay(t).apply { set(Calendar.DAY_OF_MONTH, 1); add(Calendar.MONTH, -back) }.timeInMillis
        fun startOfYear(t: Long, back: Int = 0) = startOfDay(t).apply { set(Calendar.DAY_OF_YEAR, 1); add(Calendar.YEAR, -back) }.timeInMillis
        return when (kind) {
            LAST_30 -> (now - 30 * DAY) to now + 1
            THIS_MONTH -> startOfMonth(now) to now + 1
            LAST_MONTH -> startOfMonth(now, 1) to startOfMonth(now)
            THIS_YEAR -> startOfYear(now) to now + 1
            LAST_YEAR -> startOfYear(now, 1) to startOfYear(now)
            CUSTOM -> {
                if (from == null || to == null) return null
                val a = startOfDay(from).timeInMillis
                val b = startOfDay(to).apply { add(Calendar.DAY_OF_MONTH, 1) }.timeInMillis
                if (b <= a) null else a to b
            }
            else -> null
        }
    }

    /** Whether [t] lies in [span] (everything when there is no span). */
    fun contains(span: Pair<Long, Long>?, t: Long?): Boolean = span == null || (t != null && t >= span.first && t < span.second)
}

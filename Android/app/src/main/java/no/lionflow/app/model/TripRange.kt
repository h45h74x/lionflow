package no.lionflow.app.model

import java.util.Calendar
import java.util.TimeZone

/**
 * A free date range for the trips screen, in the phone's own calendar: [from] is local midnight of the first day,
 * [until] local midnight of the day after the last (so the last day is included whole).
 */
data class TripRange(val from: Long, val until: Long) {
    /** How many days back from [now] trips have to be loaded to cover this range. */
    fun daysBack(now: Long): Int = ((now - from + 86_399_999L) / 86_400_000L).toInt().coerceAtLeast(1)

    operator fun contains(millis: Long) = millis in from until until

    /** One bar of the chart: trips starting in [start, end). */
    data class Bucket(val start: Long, val end: Long)
    enum class Step { Day, Week, Month }

    /** The step the chart uses: days up to two weeks, weeks up to about three months, months beyond that. */
    fun step(tz: TimeZone = TimeZone.getDefault()): Step {
        val days = dayCount(tz)
        return when { days <= 14 -> Step.Day; days <= 98 -> Step.Week; else -> Step.Month }
    }

    /** Calendar days in the range (a day with a DST change still counts once). */
    fun dayCount(tz: TimeZone = TimeZone.getDefault()): Int {
        val c = cal(tz, from); var n = 0
        while (c.timeInMillis < until) { n++; c.add(Calendar.DAY_OF_MONTH, 1) }
        return n
    }

    /** The chart's bars, from the first day to the last; weeks start on Monday, months on the 1st, cut to the range. */
    fun buckets(tz: TimeZone = TimeZone.getDefault()): List<Bucket> {
        val step = step(tz)
        val c = cal(tz, from)
        when (step) {
            Step.Day -> {}
            Step.Week -> while (c.get(Calendar.DAY_OF_WEEK) != Calendar.MONDAY) c.add(Calendar.DAY_OF_MONTH, -1)
            Step.Month -> c.set(Calendar.DAY_OF_MONTH, 1)
        }
        val out = ArrayList<Bucket>()
        while (c.timeInMillis < until) {
            val s = c.timeInMillis
            when (step) {
                Step.Day -> c.add(Calendar.DAY_OF_MONTH, 1)
                Step.Week -> c.add(Calendar.DAY_OF_MONTH, 7)
                Step.Month -> c.add(Calendar.MONTH, 1)
            }
            out += Bucket(maxOf(s, from), minOf(c.timeInMillis, until))
        }
        return out
    }

    companion object {
        private val UTC = TimeZone.getTimeZone("UTC")

        private fun cal(tz: TimeZone, millis: Long) = Calendar.getInstance(tz).apply {
            timeInMillis = millis
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }

        /** Local midnight of the day [millis] falls on. */
        fun startOfDay(millis: Long, tz: TimeZone = TimeZone.getDefault()): Long = cal(tz, millis).timeInMillis

        /**
         * From a date picker's answer. The Material date picker gives each chosen day as UTC midnight; the same
         * calendar day is taken here in the phone's time zone. The days may come in either order.
         */
        fun fromPicker(utcStart: Long, utcEnd: Long, tz: TimeZone = TimeZone.getDefault()): TripRange {
            fun local(utc: Long): Calendar {
                val u = Calendar.getInstance(UTC).apply { timeInMillis = utc }
                return Calendar.getInstance(tz).apply {
                    clear(); set(u.get(Calendar.YEAR), u.get(Calendar.MONTH), u.get(Calendar.DAY_OF_MONTH), 0, 0, 0)
                }
            }
            val a = local(minOf(utcStart, utcEnd)).timeInMillis
            val b = local(maxOf(utcStart, utcEnd)).apply { add(Calendar.DAY_OF_MONTH, 1) }.timeInMillis
            return TripRange(a, b)
        }

        /** The other way: the UTC midnight a date picker uses for the local day [millis] falls on. */
        fun toPicker(millis: Long, tz: TimeZone = TimeZone.getDefault()): Long {
            val l = Calendar.getInstance(tz).apply { timeInMillis = millis }
            return Calendar.getInstance(UTC).apply {
                clear(); set(l.get(Calendar.YEAR), l.get(Calendar.MONTH), l.get(Calendar.DAY_OF_MONTH), 0, 0, 0)
            }.timeInMillis
        }
    }
}

package no.lionflow.app.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class TripRangeTest {
    private val rome = TimeZone.getTimeZone("Europe/Rome")
    private val utc = TimeZone.getTimeZone("UTC")

    private fun at(tz: TimeZone, y: Int, m: Int, d: Int, h: Int = 0, min: Int = 0) =
        Calendar.getInstance(tz).apply { clear(); set(y, m - 1, d, h, min, 0) }.timeInMillis

    @Test fun pickerDaysBecomeLocalDays() {
        // The picker says 3 Nov .. 5 Nov as UTC midnights; in Rome that's 3 Nov 00:00 to 6 Nov 00:00 local.
        val r = TripRange.fromPicker(at(utc, 2026, 11, 3), at(utc, 2026, 11, 5), rome)
        assertEquals(at(rome, 2026, 11, 3), r.from)
        assertEquals(at(rome, 2026, 11, 6), r.until)
        assertTrue(at(rome, 2026, 11, 3, 0, 10) in r)   // 23:10 UTC on 2 Nov, still the 3rd in Rome
        assertTrue(at(rome, 2026, 11, 5, 23, 59) in r)
        assertFalse(at(rome, 2026, 11, 6, 0, 0) in r)
        assertFalse(at(rome, 2026, 11, 2, 23, 59) in r)
        assertEquals(3, r.dayCount(rome))
    }

    @Test fun sameDayOrReversedDays() {
        val one = TripRange.fromPicker(at(utc, 2026, 11, 3), at(utc, 2026, 11, 3), rome)
        assertEquals(1, one.dayCount(rome))
        val rev = TripRange.fromPicker(at(utc, 2026, 11, 5), at(utc, 2026, 11, 3), rome)
        assertEquals(TripRange.fromPicker(at(utc, 2026, 11, 3), at(utc, 2026, 11, 5), rome), rev)
    }

    @Test fun roundTripToPicker() {
        val local = at(rome, 2026, 3, 29, 1, 30)   // DST change night
        assertEquals(at(utc, 2026, 3, 29), TripRange.toPicker(local, rome))
        val r = TripRange.fromPicker(TripRange.toPicker(local, rome), TripRange.toPicker(local, rome), rome)
        assertEquals(at(rome, 2026, 3, 29), r.from)
        assertEquals(at(rome, 2026, 3, 30), r.until)   // 23 hours long, still one day
        assertEquals(1, r.dayCount(rome))
        assertEquals(1, r.buckets(rome).size)
    }

    @Test fun shortRangeIsDaily() {
        val r = TripRange.fromPicker(at(utc, 2026, 10, 20), at(utc, 2026, 11, 2), rome)   // 14 days across DST end
        assertEquals(TripRange.Step.Day, r.step(rome))
        val b = r.buckets(rome)
        assertEquals(14, b.size)
        assertEquals(r.from, b.first().start)
        assertEquals(r.until, b.last().end)
        for (i in 1 until b.size) assertEquals(b[i - 1].end, b[i].start)
        assertEquals(at(rome, 2026, 10, 25), b[5].start)
        assertEquals(at(rome, 2026, 10, 26), b[5].end)   // 25 hours long
    }

    @Test fun mediumRangeIsWeeklyFromMonday() {
        // Wed 4 Nov .. Sun 29 Nov 2026
        val r = TripRange.fromPicker(at(utc, 2026, 11, 4), at(utc, 2026, 11, 29), rome)
        assertEquals(TripRange.Step.Week, r.step(rome))
        val b = r.buckets(rome)
        assertEquals(4, b.size)
        assertEquals(r.from, b[0].start)                      // cut to the range
        assertEquals(at(rome, 2026, 11, 9), b[0].end)          // next Monday
        assertEquals(at(rome, 2026, 11, 23), b[3].start)
        assertEquals(r.until, b[3].end)
    }

    @Test fun longRangeIsMonthly() {
        val r = TripRange.fromPicker(at(utc, 2026, 1, 15), at(utc, 2026, 6, 10), rome)
        assertEquals(TripRange.Step.Month, r.step(rome))
        val b = r.buckets(rome)
        assertEquals(6, b.size)
        assertEquals(r.from, b[0].start)
        assertEquals(at(rome, 2026, 2, 1), b[0].end)
        assertEquals(at(rome, 2026, 6, 1), b[5].start)
        assertEquals(r.until, b[5].end)
    }

    @Test fun daysBackCoversTheFirstDay() {
        val r = TripRange.fromPicker(at(utc, 2026, 11, 1), at(utc, 2026, 11, 3), rome)
        assertEquals(31, r.daysBack(at(rome, 2026, 12, 1, 22, 0)))
        assertEquals(1, TripRange(at(rome, 2026, 12, 1), at(rome, 2026, 12, 2)).daysBack(at(rome, 2026, 12, 1, 0, 0)))
    }
}

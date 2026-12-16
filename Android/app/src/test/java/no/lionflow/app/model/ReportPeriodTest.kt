package no.lionflow.app.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class ReportPeriodTest {
    private val zone = TimeZone.getTimeZone("Europe/Oslo")
    private fun at(y: Int, m: Int, d: Int, h: Int = 0) = Calendar.getInstance(zone).apply { clear(); set(y, m - 1, d, h, 0, 0) }.timeInMillis
    private val now = at(2026, 12, 16, 9)

    @Test fun months() {
        assertEquals(at(2026, 12, 1) to now + 1, ReportPeriod.range(ReportPeriod.THIS_MONTH, now, zone = zone))
        assertEquals(at(2026, 11, 1) to at(2026, 12, 1), ReportPeriod.range(ReportPeriod.LAST_MONTH, now, zone = zone))
    }

    @Test fun years() {
        assertEquals(at(2026, 1, 1) to now + 1, ReportPeriod.range(ReportPeriod.THIS_YEAR, now, zone = zone))
        assertEquals(at(2025, 1, 1) to at(2026, 1, 1), ReportPeriod.range(ReportPeriod.LAST_YEAR, now, zone = zone))
    }

    @Test fun pickedDatesTakeWholeDays() {
        val r = ReportPeriod.range(ReportPeriod.CUSTOM, now, at(2026, 3, 5, 14), at(2026, 3, 7, 8), zone)
        assertEquals(at(2026, 3, 5) to at(2026, 3, 8), r)
        assertTrue(ReportPeriod.contains(r, at(2026, 3, 7, 23)))
        assertNull(ReportPeriod.range(ReportPeriod.CUSTOM, now, at(2026, 3, 7), at(2026, 3, 5), zone))
        assertNull(ReportPeriod.range(ReportPeriod.ALL, now, zone = zone))
    }
}

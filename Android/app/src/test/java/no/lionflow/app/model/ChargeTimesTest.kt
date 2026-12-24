package no.lionflow.app.model

import no.lionflow.app.model.ChargeTimes.Window
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChargeTimesTest {
    private fun t(h: Int, m: Int = 0) = h * 60 + m
    // EDF "heures creuses" at midday and from 1 at night.
    private val edf = listOf(Window(t(1), t(7)), Window(t(12), t(14)))

    @Test fun insideEitherWindow() {
        assertTrue(ChargeTimes.inside(t(3), edf))
        assertTrue(ChargeTimes.inside(t(13, 30), edf))
        assertFalse(ChargeTimes.inside(t(7), edf))
        assertFalse(ChargeTimes.inside(t(9), edf))
        assertFalse(ChargeTimes.inside(t(0, 30), edf))
    }

    @Test fun windowOverMidnight() {
        val w = listOf(Window(t(22), t(6)))
        assertTrue(ChargeTimes.inside(t(23), w))
        assertTrue(ChargeTimes.inside(t(5, 59), w))
        assertFalse(ChargeTimes.inside(t(6), w))
    }

    @Test fun nextStartIsTheNextWindowToOpen() {
        assertEquals(t(12), ChargeTimes.nextStart(t(7), edf))    // end of the night window → midday
        assertEquals(t(1), ChargeTimes.nextStart(t(14), edf))    // end of the midday window → night
        assertEquals(t(12), ChargeTimes.nextStart(t(1), edf))    // a window opening now counts as tomorrow's, so midday is next
        assertEquals(t(22), ChargeTimes.nextStart(t(10), listOf(Window(t(22), t(6)))))
    }

    @Test fun currentOrNext() {
        assertEquals(edf[1], ChargeTimes.currentOrNext(t(12, 30), edf))
        assertEquals(edf[1], ChargeTimes.currentOrNext(t(9), edf))
        assertEquals(edf[0], ChargeTimes.currentOrNext(t(20), edf))
        assertEquals(null, ChargeTimes.currentOrNext(t(20), emptyList()))
    }

    @Test fun minutesUntil() {
        assertEquals(60, ChargeTimes.minutesUntil(t(23), t(0)))
        assertEquals(1440, ChargeTimes.minutesUntil(t(5), t(5)))
    }

    // 1 = Monday … 7 = Sunday. Night hours every day, and extra cheap hours at midday on the weekend only.
    @Test fun weekendOnlyWindow() {
        val ws = listOf(Window(t(1), t(7)), Window(t(11), t(17), ChargeTimes.WEEKENDS))
        assertFalse(ChargeTimes.inside(t(12), 3, ws))
        assertTrue(ChargeTimes.inside(t(12), 6, ws))
        assertTrue(ChargeTimes.inside(t(3), 3, ws))
        assertEquals(t(1), ChargeTimes.nextStart(t(7), 3, ws))    // Wednesday morning: the night, not midday
        assertEquals(t(11), ChargeTimes.nextStart(t(7), 6, ws))   // Saturday morning: midday
        assertEquals(t(1), ChargeTimes.nextStart(t(17), 7, ws))
        assertEquals(ws[0], ChargeTimes.currentOrNext(t(9), 2, ws))
        assertEquals(ws[1], ChargeTimes.currentOrNext(t(9), 6, ws))
    }

    @Test fun weekdayWindowOverMidnight() {
        val w = Window(t(23), t(6), ChargeTimes.WEEKDAYS)
        assertTrue(ChargeTimes.inside(t(2), 6, w))     // Friday night into Saturday
        assertFalse(ChargeTimes.inside(t(23, 30), 6, w))
        assertFalse(ChargeTimes.inside(t(2), 1, w))    // Sunday night into Monday
        assertTrue(ChargeTimes.inside(t(23, 30), 1, w))
        assertEquals(2 * 1440 + 16 * 60, ChargeTimes.minutesUntilStart(t(7), 6, w))   // Saturday 07:00 → Monday 23:00
    }

    @Test fun everyDayIsAsBefore() {
        assertEquals(ChargeTimes.inside(t(3), edf), ChargeTimes.inside(t(3), 3, edf))
        assertEquals(ChargeTimes.nextStart(t(7), edf), ChargeTimes.nextStart(t(7), 4, edf))
    }
}

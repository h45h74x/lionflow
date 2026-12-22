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
}

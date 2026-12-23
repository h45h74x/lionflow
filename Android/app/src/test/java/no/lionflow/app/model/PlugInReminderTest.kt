package no.lionflow.app.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlugInReminderTest {
    private fun t(h: Int, m: Int = 0) = h * 60 + m

    @Test fun dueFromTheTimeForThreeHoursOncePerDay() {
        assertNull(PlugInReminder.dueDay(t(21, 29), 100, t(21, 30), null))
        assertEquals(100L, PlugInReminder.dueDay(t(21, 30), 100, t(21, 30), null))
        assertEquals(100L, PlugInReminder.dueDay(t(23, 45), 100, t(21, 30), 99))
        assertNull(PlugInReminder.dueDay(t(23, 45), 100, t(21, 30), 100))   // already sent today
        assertNull(PlugInReminder.dueDay(t(0, 31), 101, t(21, 30), null))   // more than 3 hours late
    }

    @Test fun aTimeBeforeMidnightIsStillThatDaysReminderAfterMidnight() {
        assertEquals(100L, PlugInReminder.dueDay(t(0, 30), 101, t(23, 0), 99))
        assertNull(PlugInReminder.dueDay(t(0, 30), 101, t(23, 0), 100))
    }

    @Test fun onlyWhenUnpluggedAndBelowTheLevel() {
        assertTrue(PlugInReminder.needsPlugging("Electric", false, 32.0, 40))
        assertFalse(PlugInReminder.needsPlugging("Electric", true, 32.0, 40))
        assertFalse(PlugInReminder.needsPlugging("Electric", false, 40.0, 40))
        assertFalse(PlugInReminder.needsPlugging("Fuel", false, 10.0, 40))
        assertFalse(PlugInReminder.needsPlugging("Hybrid", false, null, 40))
    }
}

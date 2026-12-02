package no.lionflow.app.model

import no.lionflow.app.work.SmartSchedule
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartLimitsTest {
    @Test fun coldAndWarmOnTheirOwn() {
        // Run below 10 or above 23, skip in between.
        assertTrue(SmartSchedule.smartTempOk("both", 10, 23, 4.0))
        assertTrue(SmartSchedule.smartTempOk("both", 10, 23, 27.0))
        assertFalse(SmartSchedule.smartTempOk("both", 10, 23, 15.0))
        assertFalse(SmartSchedule.smartTempOk("both", 10, 23, 10.0))
        assertTrue(SmartSchedule.smartTempOk("below", 10, 23, 9.0))
        assertFalse(SmartSchedule.smartTempOk("below", 10, 23, 27.0))
        assertTrue(SmartSchedule.smartTempOk("above", 10, 23, 24.0))
        assertTrue(SmartSchedule.smartTempOk("any", 10, 23, 15.0))
    }
}

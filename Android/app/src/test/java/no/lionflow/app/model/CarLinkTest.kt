package no.lionflow.app.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CarLinkTest {
    private val now = 1_800_000_000_000L
    private val min = 60_000L

    @Test fun freshWithinAnHour() = assertEquals(CarLink.Level.Fresh, CarLink.level(now - 59 * min, now, false, false, false))
    @Test fun oldAfterAnHour() = assertEquals(CarLink.Level.Old, CarLink.level(now - 61 * min, now, false, false, false))
    @Test fun lostAfterADay() = assertEquals(CarLink.Level.Lost, CarLink.level(now - 25 * 60 * min, now, false, false, false))
    @Test fun movingIsFresh() = assertEquals(CarLink.Level.Fresh, CarLink.level(now - 5 * 60 * min, now, true, false, false))
    @Test fun unreachableIsLost() = assertEquals(CarLink.Level.Lost, CarLink.level(now, now, false, true, false))
    @Test fun nothingWithoutReport() = assertNull(CarLink.level(null, now, false, false, false))
    @Test fun nothingWithoutLiveData() = assertNull(CarLink.level(now, now, false, true, true))
}

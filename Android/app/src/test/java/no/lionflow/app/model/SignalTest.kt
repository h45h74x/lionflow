package no.lionflow.app.model

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The car's mobile signal: read from its position, shown as 0 to 5 bars like a phone. */
class SignalTest {
    @Test fun barsLikeAPhone() {
        assertEquals(0, Signal.bars(0))
        assertEquals(1, Signal.bars(7))   // "7 - bad" in another app
        assertEquals(1, Signal.bars(9))
        assertEquals(2, Signal.bars(10))
        assertEquals(3, Signal.bars(17))
        assertEquals(4, Signal.bars(24))
        assertEquals(5, Signal.bars(31))
        assertNull(Signal.bars(99))       // unknown
        assertNull(Signal.bars(-1))
        assertNull(Signal.bars(null))
    }

    @Test fun readFromThePosition() {
        fun parse(q: String) = VehicleStatus.parse(JSONObject("""{"lastPosition":{"properties":{"signalQuality":$q}}}"""), null)
        assertEquals(7, parse("7").signalQuality)
        assertNull(parse("99").signalQuality)
        assertNull(parse("null").signalQuality)
        assertNull(VehicleStatus.parse(JSONObject("{}"), null).signalQuality)
    }
}

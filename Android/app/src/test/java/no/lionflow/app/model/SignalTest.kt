package no.lionflow.app.model

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The car's GPS signal quality, read from its last position. */
class SignalTest {
    @Test fun readFromThePosition() {
        fun parse(q: String) = VehicleStatus.parse(JSONObject("""{"lastPosition":{"properties":{"signalQuality":$q}}}"""), null)
        assertEquals(7, parse("7").signalQuality)
        assertEquals(9, parse("9").signalQuality)
        assertNull(parse("99").signalQuality)
        assertNull(parse("null").signalQuality)
        assertNull(VehicleStatus.parse(JSONObject("{}"), null).signalQuality)
    }
}

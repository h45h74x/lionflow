package no.lionflow.app.model

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EngineTempsTest {
    private fun car(thermic: String) = JSONObject("""{"engines":[{"type":"Thermic","extension":{"thermic":$thermic}}]}""")

    @Test fun coolantAndOil() {
        val j = car("""{"coolant":{"temp":88},"oil":{"temp":94.5}}""")
        assertEquals(88.0, EngineTemps.coolant(j)!!, 1e-9)
        assertEquals(94.5, EngineTemps.oil(j)!!, 1e-9)
    }

    @Test fun notSent() {
        assertNull(EngineTemps.coolant(JSONObject("{}")))
        assertNull(EngineTemps.oil(car("""{"coolant":{"temp":88}}""")))
        assertNull(EngineTemps.coolant(car("""{"coolant":{"temp":null}}""")))
        assertNull(EngineTemps.coolant(JSONObject("""{"engines":[{"type":"Electric"}]}""")))
    }

    @Test fun noReadingCodes() {
        assertNull(EngineTemps.coolant(car("""{"coolant":{"temp":-40}}""")))
        assertNull(EngineTemps.oil(car("""{"oil":{"temp":255}}""")))
    }
}

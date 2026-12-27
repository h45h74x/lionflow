package no.lionflow.app.car

import org.junit.Assert.assertEquals
import org.junit.Test

/** Voice search in the car: the language it listens in, and the place in what was said. */
class SpokenTest {
    @Test fun theLanguageOfTheCountryTheCarIsIn() {
        // Whatever the phone and the app are set to.
        assertEquals("nb-NO", Spoken.language("NO", listOf("en", "en")))
        assertEquals("sv-SE", Spoken.language("SE", listOf("nb", "en")))
        assertEquals("da-DK", Spoken.language("dk", listOf("nb")))
        assertEquals("de-DE", Spoken.language("DE", listOf("en")))
        // More than one language there: the driver's own if it is one of them.
        assertEquals("nl-BE", Spoken.language("BE", listOf("en", "nl")))
        assertEquals("fr-CH", Spoken.language("CH", listOf("fr")))
        assertEquals("de-CH", Spoken.language("CH", listOf("nb")))
        // Not known where: the driver's own language.
        assertEquals("nb-NO", Spoken.language(null, listOf("nb", "en")))
        assertEquals("nb-NO", Spoken.language(null, listOf("no")))
        assertEquals("en-GB", Spoken.language("ZZ", listOf("")))
    }

    @Test fun onlyThePlace() {
        assertEquals("Oslo", Spoken.place("Naviger til Oslo"))
        assertEquals("Verdalsøra", Spoken.place("kjør meg til Verdalsøra."))
        assertEquals("Göteborg", Spoken.place("Navigera till Göteborg"))
        assertEquals("København", Spoken.place("kør til København"))
        assertEquals("Kiel", Spoken.place("Fahre nach Kiel"))
        assertEquals("Paris", Spoken.place("emmène-moi à Paris"))
        assertEquals("the airport", Spoken.place("take me to the airport"))
        // A place that only starts like one of those is left alone.
        assertEquals("Tiller", Spoken.place("Tiller"))
        assertEquals("Gågata 5", Spoken.place("Gågata 5"))
        assertEquals("Storgata 12", Spoken.place(" Storgata 12 "))
        assertEquals("Vågå", Spoken.place("Vågå"))
    }
}

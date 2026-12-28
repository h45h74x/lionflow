package no.lionflow.app.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The recall button opens the brand's own page for the country, or a search where none is known. */
class RecallsTest {
    @Test fun opensTheOfficialPageOfBrandAndCountry() {
        assertEquals("https://www.dsautomobiles.fr/votreds/votreds-et-vous/campagne-de-rappel.html", Recalls.url(Brand.DS, "FR"))
        assertEquals("https://www.peugeot.no/din-bil/vedlikehold-din-bil/kontroller-utestaende-innkallingsaksjoner.html", Recalls.url(Brand.PEUGEOT, "no"))
        assertEquals("https://www.vauxhall.co.uk/owners/maintenance-and-repair/vehicle-recall-check.html", Recalls.url(Brand.VAUXHALL, "GB"))
    }

    @Test fun searchesWhereNoPageIsKnown() {
        assertNull(Recalls.page(Brand.CITROEN, "JP"))
        assertEquals("https://www.google.com/search?q=Citro%C3%ABn+recall+VIN+check+Japan", Recalls.url(Brand.CITROEN, "JP"))
        assertTrue(Recalls.url(Brand.DS, "NO").contains("DS+Automobiles"))
    }
}

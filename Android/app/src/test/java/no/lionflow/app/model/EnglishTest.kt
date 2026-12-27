package no.lionflow.app.model

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The app's texts are written in British English; the last column of the file has them in American English where they differ. */
class EnglishTest {
    private val rows = File("src/main/assets/l10n.tsv").readLines().map { it.split('\t') }

    @Test fun everyBritishWordHasItsAmericanOne() {
        assertEquals("en-US", rows[0].last())
        val british = Regex("colour|\\bgrey|\\btyre|\\blitre|kilomet?re|\\bmetre|\\bcentre\\b|favourite|cancelled|\\bpetrol|motorway|\\bboot\\b|\\bbonnet|car park\\b|holiday", RegexOption.IGNORE_CASE)
        for (r in rows.drop(1)) {
            assertTrue("columns: ${r[0]}", r.size in 14..15)
            if (british.containsMatchIn(r[0])) assertTrue("no American text for: ${r[0]}", r.size == 15)
            if (r.size == 15) {
                assertTrue("still British: ${r[14]}", !british.containsMatchIn(r[14]))
                val holes = Regex("\\{\\d\\}")
                assertEquals(r[0], holes.findAll(r[0]).map { it.value }.toList(), holes.findAll(r[14]).map { it.value }.toList())
            }
        }
    }
}

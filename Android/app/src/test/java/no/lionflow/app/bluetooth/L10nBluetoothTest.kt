package no.lionflow.app.bluetooth

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class L10nBluetoothTest {
    private fun rows(name: String) = File("src/main/assets/$name").readLines(Charsets.UTF_8).filter { it.isNotEmpty() }.map { it.split('\t') }
    private val bt get() = rows("l10n-bluetooth.tsv")
    private val ph = Regex("\\{\\d\\}")

    @Test fun headerMatchesL10nTsv() {
        assertEquals(rows("l10n.tsv")[0], bt[0])
    }

    @Test fun everyRowHasEveryLanguage() {
        assertTrue(bt.size > 1)
        for (r in bt) { assertEquals(r[0], bt[0].size, r.size); assertTrue(r[0], r.all { it.isNotBlank() }) }
    }

    @Test fun noDuplicateEnglishKeysAgainstL10nTsv() {
        val up = rows("l10n.tsv").map { it[0] }.toSet()
        assertEquals(emptyList<String>(), bt.drop(1).map { it[0] }.filter { it in up })
    }

    @Test fun noDuplicateEnglishKeysInsideFile() {
        val k = bt.drop(1).map { it[0] }
        assertEquals(k.size, k.toSet().size)
    }

    @Test fun germanAddressesTheUserFormally() {
        val de = bt[0].indexOf("de")
        assertEquals(emptyList<String>(), bt.drop(1).map { it[de] }.filter { Regex("\\b([Dd]u|[Dd]ein\\w*)\\b").containsMatchIn(it) })
    }

    @Test fun signInNoticeIsTranslated() {
        assertTrue((bt + rows("l10n.tsv")).any { it[0] == "Signed out — please sign in again" })
    }

    @Test fun templatePlaceholdersMatchAcrossLanguages() {
        for (r in bt.drop(1)) {
            val want = ph.findAll(r[0]).map { it.value }.toSet()
            r.forEachIndexed { i, c -> assertEquals("${r[0]} col $i", want, ph.findAll(c).map { it.value }.toSet()) }
        }
    }
}

package no.lionflow.app.ui.l10n

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/** Texts the app puts together from parts, with sample values: no English may be left over. */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [34], application = android.app.Application::class)
class L10nComposedTest {
    /** A composed text, and the English that must be gone from it. */
    private val composed = listOf(
        "Charging at 11 kW (est.) · 1 h 2 min left" to listOf(" at ", "left"),
        "Charging at 11 kW (est.) · 1 h 2 min left to 80 %" to listOf(" at ", "left", " to "),
        "Since May 2025." to listOf("Since"),
        "Since May 2025. Peugeot's trip history only goes back to Jun 2025, so this may be too low." to listOf("Since", "history"),
        "In 500 km (at ≈ 20000 km)" to listOf("(at "),
    )

    private fun use(lang: String) = L10n.init(RuntimeEnvironment.getApplication(), lang)

    @After fun english() = L10n.setPreference("en")

    @Test fun noEnglishLeftInAnyLanguage() {
        val left = ArrayList<String>()
        for ((lang, _) in L10n.OPTIONS.filter { it.first !in setOf("system", "en", L10n.US) }) {
            use(lang)
            for ((s, english) in composed) {
                val out = tr(s)
                if (english.any { it in out }) left += "$lang: $out"
            }
        }
        assertEquals("", left.joinToString("\n"))
    }

    @Test fun german() {
        use("de")
        assertEquals("Lädt mit 11 kW (gesch.) · noch 1 Std. 2 Min.", tr("Charging at 11 kW (est.) · 1 h 2 min left"))
        assertEquals("Lädt mit 11 kW (gesch.) · noch 1 Std. 2 Min. bis 80 %", tr("Charging at 11 kW (est.) · 1 h 2 min left to 80 %"))
        assertEquals("Seit May 2025.", tr("Since May 2025."))
        assertEquals("In 500 km (bei ≈ 20000 km)", tr("In 500 km (at ≈ 20000 km)"))
        assertEquals("Offen: 3", tr("3 open"))
        assertEquals("12 Min. · Ø 45 km/h", tr("12 min · 45 km/h avg"))
        assertEquals("12 Min. · Ø 30 mph", tr("12 min · 30 mph avg"))
    }

    private fun eachLanguage(check: (String) -> Unit) {
        for ((lang, _) in L10n.OPTIONS.filter { it.first !in setOf("system", "en", L10n.US) }) { use(lang); check(lang) }
    }

    @Test fun openDoorsReadTheSameForAnyNumber() = eachLanguage { lang ->
        for (n in listOf(1, 5)) {
            val out = tr("$n open")
            // The form of "Open: {0}", which needs no plural. It holds the number and the language's own word.
            assertEquals(lang, tr("Open: $n"), out)
            assertTrue("$lang: $out", "$n" in out && out != "$n open")
        }
    }

    @Test fun averageSignStaysOnTheSpeed() = eachLanguage { lang ->
        for (speed in listOf("45 km/h avg", "30 mph avg")) {
            val out = tr("12 min · $speed")
            assertTrue("$lang: $out", out.startsWith("12 ") && out.endsWith(" · " + tr(speed)))
        }
    }
}

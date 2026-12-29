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

/** Templates from the real l10n.tsv, among them those that use a value twice. */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [34], application = android.app.Application::class)
class L10nTest {
    private val colder = "Schedules run when the forecast is colder than 5°C, and are skipped when it is 5°C or warmer."
    private val warmer = "Schedules run when the forecast is warmer than 73°F, and are skipped when it is 73°F or colder."

    private fun use(lang: String) = L10n.init(RuntimeEnvironment.getApplication(), lang)

    @After fun english() = L10n.setPreference("en")

    @Test fun repeatedValueTranslates() {
        use("de")
        assertEquals("Zeitpläne laufen, wenn die Vorhersage kälter als 5°C ist, und werden bei 5°C oder wärmer übersprungen.", tr(colder))
        assertEquals("Zeitpläne laufen, wenn die Vorhersage wärmer als 73°F ist, und werden bei 73°F oder kälter übersprungen.", tr(warmer))
        use("fi")
        assertEquals("Aikataulut käyvät, kun ennuste on kylmempi kuin 5°C, ja ohitetaan, kun on 5°C tai lämpimämpää.", tr(colder))
        assertEquals("Aikataulut käyvät, kun ennuste on lämpimämpi kuin 73°F, ja ohitetaan, kun on 73°F tai kylmempää.", tr(warmer))
    }

    @Test fun repeatedValueTranslatesInEveryLanguage() {
        for ((lang, _) in L10n.OPTIONS.filter { it.first !in setOf("system", "en", L10n.US) }) {
            use(lang)
            for (s in listOf(colder, warmer)) {
                val out = tr(s)
                assertTrue("$lang: $out", !out.startsWith("Schedules run"))
                assertTrue("$lang: $out", !out.contains("{0}"))
            }
        }
    }

    @Test fun differentValuesDoNotMatch() {
        use("de")
        val s = colder.replace("is 5°C or", "is 6°C or")
        assertTrue(tr(s), !tr(s).startsWith("Zeitpläne")) // the shorter "{0} or {1}" still fits
    }

    @Test fun normalTemplateStillTranslates() {
        use("de")
        assertEquals("Stopp bei 80 %", tr("Stop at 80 %"))
    }

    @Test fun everyRowCompiles() {
        val rows = RuntimeEnvironment.getApplication().assets.open("l10n.tsv").bufferedReader().readLines().drop(1)
        val bad = rows.map { it.substringBefore('\t') }.filter { runCatching { L10n.toRegex(it.replace("\\n", "\n")) }.isFailure }
        assertEquals(emptyList<String>(), bad)
    }
}

package no.lionflow.app.car

import java.util.Locale

/** What is said in the car: the language to listen in, and the place in "navigate to Oslo". */
internal object Spoken {
    /** The languages spoken in each country, the most usual one first. */
    private val LANGUAGES: Map<String, List<String>> = mapOf(
        "NO" to listOf("nb-NO"), "SJ" to listOf("nb-NO"), "SE" to listOf("sv-SE"), "DK" to listOf("da-DK"), "FO" to listOf("da-DK"),
        "FI" to listOf("fi-FI", "sv-SE"), "AX" to listOf("sv-SE"), "IS" to listOf("is-IS"),
        "DE" to listOf("de-DE"), "AT" to listOf("de-AT"), "CH" to listOf("de-CH", "fr-CH", "it-CH"), "LI" to listOf("de-DE"),
        "LU" to listOf("fr-FR", "de-DE"), "FR" to listOf("fr-FR"), "MC" to listOf("fr-FR"), "BE" to listOf("fr-BE", "nl-BE", "de-DE"),
        "NL" to listOf("nl-NL"), "ES" to listOf("es-ES"), "AD" to listOf("ca-ES", "es-ES"), "PT" to listOf("pt-PT"),
        "IT" to listOf("it-IT"), "SM" to listOf("it-IT"), "PL" to listOf("pl-PL"), "CZ" to listOf("cs-CZ"), "SK" to listOf("sk-SK"),
        "HU" to listOf("hu-HU"), "SI" to listOf("sl-SI"), "HR" to listOf("hr-HR"), "BA" to listOf("bs-BA"), "RS" to listOf("sr-RS"),
        "ME" to listOf("sr-RS"), "MK" to listOf("mk-MK"), "AL" to listOf("sq-AL"), "RO" to listOf("ro-RO"), "BG" to listOf("bg-BG"),
        "GR" to listOf("el-GR"), "CY" to listOf("el-GR"), "TR" to listOf("tr-TR"), "UA" to listOf("uk-UA"),
        "EE" to listOf("et-EE"), "LV" to listOf("lv-LV"), "LT" to listOf("lt-LT"),
        "GB" to listOf("en-GB"), "IE" to listOf("en-IE"), "MT" to listOf("en-GB"), "AU" to listOf("en-AU"), "NZ" to listOf("en-NZ"),
        "US" to listOf("en-US"), "CA" to listOf("en-CA", "fr-CA"),
    )

    /**
     * The language to listen in: the one spoken in [country]. Where there are several, the one the driver uses
     * ([own], the app's and the phone's) when it is among them. In a country that isn't known, the driver's own.
     */
    fun language(country: String?, own: List<String>): String {
        fun two(tag: String) = tag.take(2).lowercase(Locale.ROOT).let { if (it == "no" || it == "nn") "nb" else it }
        val there = LANGUAGES[country?.uppercase(Locale.ROOT)]
            ?: return own.firstOrNull { it.isNotBlank() }?.let { o -> LANGUAGES.values.flatten().let { all -> all.firstOrNull { it == o } ?: all.firstOrNull { two(it) == two(o) } } } ?: "en-GB"
        return there.firstOrNull { t -> own.any { two(it) == two(t) } } ?: there.first()
    }

    private val TO = listOf(
        // Norwegian, Danish, Swedish
        "(?:naviger|navigér|navigere|navigera|kjør|køyr|kør|kör|ta|tag|gå|vis vei|vis vej|visa vägen|vis veien|jeg skal|jeg vil|jag ska|jag vill)(?: meg| mig)? (?:til|till)",
        "(?:navigate|drive|go|take me|bring me|directions|get directions|i want to go)(?: me)? to",
        "(?:navigiere|navigieren|navigier|fahre|fahr|bring|bringe|route)(?: mich)? (?:nach|zum|zur|zu)",
        "(?:navigeer|rijd|rij|breng|ga)(?: me| mij)? naar",
        "(?:navigue|naviguer|conduis|emmène|amène|aller|va|itinéraire)(?:[- ]moi)? (?:à|vers|jusqu['’]à)",
        "(?:navega|navegar|conduce|llévame|ir|vamos|ve) (?:a|hasta)",
        "(?:naviga|portami|vai|guida|andiamo) (?:a|verso)",
        "(?:navegar|navega|leva-me|leve-me|ir|conduz) (?:para|até)",
        "(?:nawiguj|jedź|prowadź|zawieź mnie) do",
    ).map { Regex("^$it +", RegexOption.IGNORE_CASE) }

    /** Only the place: "Naviger til Oslo" is "Oslo". */
    fun place(said: String): String {
        val t = said.trim().trimEnd('.', ',', '?', '!').trim()
        for (r in TO) r.find(t)?.let { m -> return t.substring(m.range.last + 1).trim().ifBlank { t } }
        return t
    }
}

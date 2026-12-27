package no.lionflow.app.nav

import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt

/**
 * What the voice says that the route service doesn't: distances in full words, and whole instructions when the
 * service that writes them can't be reached. One set per language of the app. (Spoken texts, so they are kept here
 * with their grammar and not among the app's own texts.)
 */
class NavWords private constructor(val lang: String, private val t: Array<String>, private val metres: (Int) -> String, private val km: (Double) -> String, private val feet: (Int) -> String, private val miles: (Double) -> String) {
    val locale: Locale = Locale.forLanguageTag(TAGS[lang] ?: "en-GB")

    /** A round figure in words: "400 metres", "1.5 kilometres", "500 feet", "2 miles". */
    fun distance(m: Double, useMiles: Boolean): String {
        fun num(v: Double) = NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 1; isGroupingUsed = false }.format(v)
        if (useMiles) {
            val mi = m / 1609.344
            if (mi < 0.19) { val ft = ((m * 3.28084 / 50.0).roundToInt() * 50).coerceAtLeast(50); return "$ft ${feet(ft)}" }
            val v = if (mi < 3) (mi * 10).roundToInt() / 10.0 else mi.roundToInt().toDouble()
            return "${num(v)} ${miles(v)}"
        }
        if (m < 975) { val step = if (m < 100) 10 else 50; val v = ((m / step).roundToInt() * step).coerceAtLeast(10); return "$v ${metres(v)}" }
        val v = if (m < 9_500) (m / 500.0).roundToInt() / 2.0 else (m / 1000.0).roundToInt().toDouble()
        return "${num(v)} ${km(v)}"
    }

    /** "In 400 metres, turn right onto Storgata." */
    fun within(m: Double, what: String, useMiles: Boolean): String {
        // The instruction starts with a capital letter, which only matters where the voice shows its text.
        val w = if (what.length > 1 && what[0].isUpperCase() && !what[1].isUpperCase()) what.replaceFirstChar { it.lowercase(locale) } else what
        return t[IN].replace("{d}", distance(m, useMiles)).replace("{t}", w)
    }

    fun instruction(turn: Turn, road: String, toward: String, exit: Int): String {
        val base = when (turn) {
            Turn.START -> t[DRIVE]
            Turn.DESTINATION -> return t[ARRIVED]
            Turn.DESTINATION_RIGHT -> return t[ARRIVED] + " " + t[ON_RIGHT]
            Turn.DESTINATION_LEFT -> return t[ARRIVED] + " " + t[ON_LEFT]
            Turn.STRAIGHT, Turn.KEEP_STRAIGHT, Turn.RAMP -> t[STRAIGHT]
            Turn.SLIGHT_RIGHT -> t[BEAR_RIGHT]; Turn.SLIGHT_LEFT -> t[BEAR_LEFT]
            Turn.RIGHT -> t[RIGHT]; Turn.LEFT -> t[LEFT]
            Turn.SHARP_RIGHT -> t[SHARP_RIGHT]; Turn.SHARP_LEFT -> t[SHARP_LEFT]
            Turn.UTURN_RIGHT, Turn.UTURN_LEFT -> t[UTURN]
            Turn.KEEP_RIGHT -> t[KEEP_RIGHT]; Turn.KEEP_LEFT -> t[KEEP_LEFT]
            Turn.EXIT_RIGHT, Turn.RAMP_RIGHT -> t[EXIT_RIGHT]; Turn.EXIT_LEFT, Turn.RAMP_LEFT -> t[EXIT_LEFT]
            Turn.MERGE, Turn.MERGE_RIGHT, Turn.MERGE_LEFT -> t[MERGE]
            Turn.ROUNDABOUT -> if (exit > 0) t[ROUNDABOUT].replace("{n}", "$exit") else t[ROUNDABOUT_PLAIN]
            Turn.FERRY -> t[FERRY]
            Turn.FERRY_OFF -> t[FERRY_OFF]
        }
        return base + (if (toward.isNotEmpty()) " " + t[TOWARDS].replace("{x}", toward) else if (road.isNotEmpty() && turn != Turn.FERRY) " " + t[ONTO].replace("{x}", road) else "") + "."
    }

    /** Said when a charging stop is reached, and when a new way is being found. */
    val stopReached: String get() = t[STOP]

    companion object {
        private const val IN = 0; private const val DRIVE = 1; private const val ARRIVED = 2; private const val ON_RIGHT = 3; private const val ON_LEFT = 4
        private const val STRAIGHT = 5; private const val BEAR_RIGHT = 6; private const val BEAR_LEFT = 7; private const val RIGHT = 8; private const val LEFT = 9
        private const val SHARP_RIGHT = 10; private const val SHARP_LEFT = 11; private const val UTURN = 12; private const val KEEP_RIGHT = 13; private const val KEEP_LEFT = 14
        private const val EXIT_RIGHT = 15; private const val EXIT_LEFT = 16; private const val MERGE = 17; private const val ROUNDABOUT = 18; private const val ROUNDABOUT_PLAIN = 19
        private const val FERRY = 20; private const val FERRY_OFF = 21; private const val ONTO = 22; private const val TOWARDS = 23; private const val STOP = 24

        /** The voice for each language, which is also what the route service is asked to write in. */
        val TAGS = mapOf("en" to "en-GB", "en-US" to "en-US", "fr" to "fr-FR", "de" to "de-DE", "es" to "es-ES", "nb" to "nb-NO", "nl" to "nl-NL", "fi" to "fi-FI",
            "da" to "da-DK", "pt" to "pt-PT", "pl" to "pl-PL", "it" to "it-IT", "hu" to "hu-HU", "cs" to "cs-CZ", "sl" to "sl-SI")

        private fun one(single: String, many: String): (Double) -> String = { v -> if (v == 1.0) single else many }
        private fun same(s: String): (Int) -> String = { s }
        /** Slavic plurals: 1, 2 to 4, 5 and up, and parts of a whole. */
        private fun slavic(one: String, few: String, many: String, part: String): (Double) -> String = { v ->
            if (v != Math.floor(v)) part else { val n = v.toInt(); if (n == 1) one else if (n % 10 in 2..4 && n % 100 !in 12..14) few else many }
        }

        private val all: Map<String, NavWords> = listOf(
            NavWords("en", arrayOf("In {d}, {t}", "Drive", "You have arrived.", "It is on the right.", "It is on the left.", "Continue straight ahead", "Bear right", "Bear left", "Turn right", "Turn left",
                "Turn sharp right", "Turn sharp left", "Make a U-turn", "Keep right", "Keep left", "Take the exit on the right", "Take the exit on the left", "Merge", "At the roundabout, take exit {n}", "Enter the roundabout",
                "Take the ferry", "Drive off the ferry", "onto {x}", "towards {x}", "You have reached your stop."),
                same("metres"), one("kilometre", "kilometres"), same("feet"), one("mile", "miles")),
            NavWords("en-US", arrayOf("In {d}, {t}", "Drive", "You have arrived.", "It is on the right.", "It is on the left.", "Continue straight ahead", "Bear right", "Bear left", "Turn right", "Turn left",
                "Make a sharp right", "Make a sharp left", "Make a U-turn", "Keep right", "Keep left", "Take the exit on the right", "Take the exit on the left", "Merge", "At the traffic circle, take exit {n}", "Enter the traffic circle",
                "Take the ferry", "Drive off the ferry", "onto {x}", "toward {x}", "You have reached your stop."),
                same("meters"), one("kilometer", "kilometers"), same("feet"), one("mile", "miles")),
            NavWords("fr", arrayOf("Dans {d}, {t}", "Roulez", "Vous êtes arrivé.", "C'est à droite.", "C'est à gauche.", "Continuez tout droit", "Serrez légèrement à droite", "Serrez légèrement à gauche", "Tournez à droite", "Tournez à gauche",
                "Tournez franchement à droite", "Tournez franchement à gauche", "Faites demi-tour", "Restez à droite", "Restez à gauche", "Prenez la sortie à droite", "Prenez la sortie à gauche", "Insérez-vous", "Au rond-point, prenez la sortie {n}", "Entrez dans le rond-point",
                "Prenez le ferry", "Quittez le ferry", "sur {x}", "vers {x}", "Vous êtes arrivé à votre arrêt."),
                same("mètres"), { v -> if (v < 2.0) "kilomètre" else "kilomètres" }, same("pieds"), one("mile", "miles")),
            NavWords("de", arrayOf("In {d}: {t}", "Fahren Sie los", "Sie haben Ihr Ziel erreicht.", "Es liegt rechts.", "Es liegt links.", "Geradeaus weiterfahren", "Leicht rechts abbiegen", "Leicht links abbiegen", "Rechts abbiegen", "Links abbiegen",
                "Scharf rechts abbiegen", "Scharf links abbiegen", "Wenden", "Rechts halten", "Links halten", "Ausfahrt rechts nehmen", "Ausfahrt links nehmen", "Einfädeln", "Im Kreisverkehr die Ausfahrt {n} nehmen", "In den Kreisverkehr einfahren",
                "Die Fähre nehmen", "Die Fähre verlassen", "auf {x}", "Richtung {x}", "Sie haben Ihren Zwischenstopp erreicht."),
                same("Metern"), one("Kilometer", "Kilometern"), same("Fuß"), one("Meile", "Meilen")),
            NavWords("es", arrayOf("En {d}, {t}", "Conduzca", "Ha llegado.", "Está a la derecha.", "Está a la izquierda.", "Siga recto", "Gire ligeramente a la derecha", "Gire ligeramente a la izquierda", "Gire a la derecha", "Gire a la izquierda",
                "Gire cerrado a la derecha", "Gire cerrado a la izquierda", "Cambie de sentido", "Manténgase a la derecha", "Manténgase a la izquierda", "Tome la salida a la derecha", "Tome la salida a la izquierda", "Incorpórese", "En la rotonda, tome la salida {n}", "Entre en la rotonda",
                "Tome el ferry", "Salga del ferry", "hacia {x}", "dirección {x}", "Ha llegado a su parada."),
                same("metros"), one("kilómetro", "kilómetros"), same("pies"), one("milla", "millas")),
            NavWords("nb", arrayOf("Om {d}, {t}", "Kjør", "Du er fremme.", "Det er på høyre side.", "Det er på venstre side.", "Fortsett rett frem", "Sving svakt til høyre", "Sving svakt til venstre", "Sving til høyre", "Sving til venstre",
                "Sving skarpt til høyre", "Sving skarpt til venstre", "Ta en U-sving", "Hold til høyre", "Hold til venstre", "Ta avkjøringen til høyre", "Ta avkjøringen til venstre", "Flett inn", "Ta avkjørsel {n} i rundkjøringen", "Kjør inn i rundkjøringen",
                "Ta fergen", "Kjør av fergen", "inn på {x}", "mot {x}", "Du er fremme ved stoppet."),
                same("meter"), one("kilometer", "kilometer"), same("fot"), one("mile", "miles")),
            NavWords("nl", arrayOf("Over {d}, {t}", "Rijd", "U bent gearriveerd.", "Het is aan de rechterkant.", "Het is aan de linkerkant.", "Rijd rechtdoor", "Ga flauw naar rechts", "Ga flauw naar links", "Sla rechtsaf", "Sla linksaf",
                "Ga scherp naar rechts", "Ga scherp naar links", "Keer om", "Houd rechts aan", "Houd links aan", "Neem de afrit rechts", "Neem de afrit links", "Voeg in", "Neem op de rotonde afslag {n}", "Rijd de rotonde op",
                "Neem de veerpont", "Rijd van de veerpont af", "naar {x}", "richting {x}", "U hebt uw tussenstop bereikt."),
                same("meter"), one("kilometer", "kilometer"), same("voet"), one("mijl", "mijl")),
            NavWords("fi", arrayOf("{d} päästä: {t}", "Aja", "Olet perillä.", "Kohde on oikealla.", "Kohde on vasemmalla.", "Jatka suoraan", "Käänny loivasti oikealle", "Käänny loivasti vasemmalle", "Käänny oikealle", "Käänny vasemmalle",
                "Käänny jyrkästi oikealle", "Käänny jyrkästi vasemmalle", "Tee U-käännös", "Pysy oikealla", "Pysy vasemmalla", "Poistu oikealta", "Poistu vasemmalta", "Liity liikenteeseen", "Ota liikenneympyrästä poistumistie {n}", "Aja liikenneympyrään",
                "Aja lautalle", "Aja pois lautalta", "tielle {x}", "suuntaan {x}", "Olet perillä pysähdyspaikassa."),
                same("metrin"), one("kilometrin", "kilometrin"), same("jalan"), one("mailin", "mailin")),
            NavWords("da", arrayOf("Om {d}, {t}", "Kør", "Du er fremme.", "Det er på højre side.", "Det er på venstre side.", "Fortsæt ligeud", "Drej let til højre", "Drej let til venstre", "Drej til højre", "Drej til venstre",
                "Drej skarpt til højre", "Drej skarpt til venstre", "Lav en U-vending", "Hold til højre", "Hold til venstre", "Tag frakørslen til højre", "Tag frakørslen til venstre", "Flet ind", "Tag frakørsel {n} i rundkørslen", "Kør ind i rundkørslen",
                "Tag færgen", "Kør af færgen", "ad {x}", "mod {x}", "Du er fremme ved dit stop."),
                same("meter"), one("kilometer", "kilometer"), same("fod"), one("mil", "mil")),
            NavWords("pt", arrayOf("Em {d}, {t}", "Conduza", "Chegou ao destino.", "Fica à direita.", "Fica à esquerda.", "Siga em frente", "Vire ligeiramente à direita", "Vire ligeiramente à esquerda", "Vire à direita", "Vire à esquerda",
                "Vire acentuadamente à direita", "Vire acentuadamente à esquerda", "Faça inversão de marcha", "Mantenha-se à direita", "Mantenha-se à esquerda", "Saia à direita", "Saia à esquerda", "Entre na via", "Na rotunda, saia na saída {n}", "Entre na rotunda",
                "Apanhe o ferry", "Saia do ferry", "para {x}", "em direção a {x}", "Chegou à sua paragem."),
                same("metros"), one("quilómetro", "quilómetros"), same("pés"), one("milha", "milhas")),
            NavWords("pl", arrayOf("Za {d} {t}", "Jedź", "Jesteś na miejscu.", "Cel jest po prawej stronie.", "Cel jest po lewej stronie.", "Jedź prosto", "Skręć lekko w prawo", "Skręć lekko w lewo", "Skręć w prawo", "Skręć w lewo",
                "Skręć ostro w prawo", "Skręć ostro w lewo", "Zawróć", "Trzymaj się prawej strony", "Trzymaj się lewej strony", "Zjedź w prawo", "Zjedź w lewo", "Włącz się do ruchu", "Na rondzie wybierz zjazd {n}", "Wjedź na rondo",
                "Wjedź na prom", "Zjedź z promu", "na {x}", "w kierunku {x}", "Jesteś na przystanku."),
                same("metrów"), slavic("kilometr", "kilometry", "kilometrów", "kilometra"), same("stóp"), slavic("milę", "mile", "mil", "mili")),
            NavWords("it", arrayOf("Tra {d}, {t}", "Procedi", "Sei arrivato.", "Si trova a destra.", "Si trova a sinistra.", "Prosegui dritto", "Svolta leggermente a destra", "Svolta leggermente a sinistra", "Svolta a destra", "Svolta a sinistra",
                "Svolta tutto a destra", "Svolta tutto a sinistra", "Fai inversione a U", "Mantieni la destra", "Mantieni la sinistra", "Prendi l'uscita a destra", "Prendi l'uscita a sinistra", "Immettiti", "Alla rotonda, prendi l'uscita {n}", "Entra nella rotonda",
                "Prendi il traghetto", "Scendi dal traghetto", "su {x}", "verso {x}", "Sei arrivato alla tua sosta."),
                same("metri"), one("chilometro", "chilometri"), same("piedi"), one("miglio", "miglia")),
            NavWords("hu", arrayOf("{d} múlva: {t}", "Induljon el", "Megérkezett.", "A cél a jobb oldalon van.", "A cél a bal oldalon van.", "Haladjon egyenesen", "Forduljon enyhén jobbra", "Forduljon enyhén balra", "Forduljon jobbra", "Forduljon balra",
                "Forduljon élesen jobbra", "Forduljon élesen balra", "Forduljon vissza", "Tartson jobbra", "Tartson balra", "Hajtson le jobbra", "Hajtson le balra", "Soroljon be", "A körforgalomban a(z) {n}. kijáraton hajtson ki", "Hajtson be a körforgalomba",
                "Szálljon fel a kompra", "Hajtson le a kompról", "ide: {x}", "{x} felé", "Megérkezett a megállóhoz."),
                same("méter"), one("kilométer", "kilométer"), same("láb"), one("mérföld", "mérföld")),
            NavWords("cs", arrayOf("Za {d} {t}", "Jeďte", "Jste v cíli.", "Cíl je vpravo.", "Cíl je vlevo.", "Pokračujte rovně", "Odbočte mírně vpravo", "Odbočte mírně vlevo", "Odbočte vpravo", "Odbočte vlevo",
                "Odbočte ostře vpravo", "Odbočte ostře vlevo", "Otočte se", "Držte se vpravo", "Držte se vlevo", "Sjeďte vpravo", "Sjeďte vlevo", "Zařaďte se", "Na kruhovém objezdu použijte výjezd {n}", "Vjeďte na kruhový objezd",
                "Najeďte na trajekt", "Sjeďte z trajektu", "na {x}", "směrem na {x}", "Dorazili jste na zastávku."),
                same("metrů"), slavic("kilometr", "kilometry", "kilometrů", "kilometru"), same("stop"), slavic("míli", "míle", "mil", "míle")),
            NavWords("sl", arrayOf("Čez {d} {t}", "Peljite", "Prispeli ste.", "Cilj je na desni.", "Cilj je na levi.", "Nadaljujte naravnost", "Zavijte rahlo desno", "Zavijte rahlo levo", "Zavijte desno", "Zavijte levo",
                "Zavijte ostro desno", "Zavijte ostro levo", "Obrnite", "Držite se desno", "Držite se levo", "Zapeljite na izvoz desno", "Zapeljite na izvoz levo", "Vključite se", "V krožišču uporabite izvoz {n}", "Zapeljite v krožišče",
                "Zapeljite na trajekt", "Zapeljite s trajekta", "na {x}", "proti {x}", "Prispeli ste na postanek."),
                same("metrov"), { v -> if (v != Math.floor(v)) "kilometra" else when (v.toInt() % 100) { 1 -> "kilometer"; 2 -> "kilometra"; 3, 4 -> "kilometre"; else -> "kilometrov" } }, same("čevljev"),
                { v -> if (v != Math.floor(v)) "milje" else when (v.toInt() % 100) { 1 -> "miljo"; 2 -> "milji"; 3, 4 -> "milje"; else -> "milj" } }),
        ).associateBy { it.lang }

        fun of(lang: String): NavWords = all[lang] ?: all.getValue("en")
        val languages: Set<String> get() = all.keys
    }
}

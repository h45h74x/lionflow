package no.lionflow.app.model

import java.net.URLEncoder
import java.util.Locale

/**
 * The carmaker's own page where a VIN is checked for open recalls. Each brand has one per country, at an address of its own,
 * so they are listed here; only pages that were opened and have the VIN check are in the list. The same list is in the iPhone app.
 */
object Recalls {
    private val pages: Map<Brand, Map<String, String>> = mapOf(
        Brand.PEUGEOT to mapOf(
            "NO" to "peugeot.no/din-bil/vedlikehold-din-bil/kontroller-utestaende-innkallingsaksjoner.html",
            "SE" to "peugeot.se/servicetjanster/service-och-underhall/aterkallelsekampanjer.html",
            "DK" to "peugeot.dk/service-og-tilbehoer/vedligehold-din-bil/tilbagekaldelser.html",
            "GB" to "peugeot.co.uk/tools/recall-campaigns.html",
            "IE" to "peugeot.ie/owners/maintain-your-car/recall.html",
            "FR" to "peugeot.fr/tools/campagnes-de-rappel.html",
            "BE" to "peugeot.be/nl/tools/de-terugroepacties.html",
            "LU" to "peugeot.lu/tools/campagnes-de-rappel.html",
            "NL" to "peugeot.nl/services-en-onderhoud/onderhoud-uw-auto/kwaliteitsverbeteringen.html",
            "DE" to "peugeot.de/tools/pruefung-ihres-fahrzeugs-auf-rueckrufaktionen.html",
            "AT" to "peugeot.at/service-und-wartung/meinen-peugeot-warten/pruefung-ihres-fahrzeugs-auf-rueckrufaktionen.html",
            "CH" to "peugeot.ch/fr/entretien-services/entretien-vehicule/campagnes-de-rappel.html",
            "IT" to "peugeot.it/tools/campagne-di-richiamo.html",
            "ES" to "peugeot.es/herramientas/verificar-campanas.html",
            "PT" to "peugeot.pt/links-uteis/verificar-as-campanhas-de-recuperacao-para-o-seu-veiculo.html",
            "PL" to "peugeot.pl/lacza/Kampanie-przywolawcze.html",
            "CZ" to "peugeot.cz/majitele-vozu/poprodejni-servis-peugeot/svolavaci-akce.html",
            "SK" to "peugeot.sk/servis-a-prislusenstvo/popredajne-sluzby/zvolavacie-akcie.html",
            "HR" to "peugeot.hr/vlasnici/opoziv.html",
            "AU" to "peugeot.com.au/owners/recall-campaigns.html",
        ),
        Brand.CITROEN to mapOf(
            "NO" to "citroen.no/vedlikehold/innkallingsaskjoner.html",
            "SE" to "citroen.se/underhall/aterkallelsekampanjer.html",
            "DK" to "citroen.dk/service-og-tilbehoer/fabrikskampagner.html",
            "FI" to "citroen.fi/huolto/takaisinkutsukampanjat.html",
            "GB" to "citroen.co.uk/owners/safety-recall-check.html",
            "IE" to "citroen.ie/maintain/recall-campaigns.html",
            "FR" to "citroen.fr/entretenir/campagnes-de-rappel.html",
            "BE" to "citroen.be/fr/prestations-apres-vente/je-souhaite/campagne-de-rappel.html",
            "LU" to "citroen.lu/entretenir/campagnes-de-rappel.html",
            "NL" to "citroen.nl/onderhoud/kwaliteitsverbeteringen.html",
            "DE" to "citroen.de/wartung-services/rueckrufaktion-pruefung.html",
            "AT" to "citroen.at/wartung/rueckrufaktion-pruefung.html",
            "CH" to "citroen.ch/de/wartung/recall-campaigns.html",
            "IT" to "citroen.it/post-vendita/campagne-di-richiamo.html",
            "ES" to "citroen.es/posventa/recall-campaigns.html",
            "PT" to "citroen.pt/manutencao/campanhas.html",
            "PL" to "citroen.pl/serwis/kampanie-przywolawcze.html",
            "CZ" to "citroen.cz/udrzba/svolavaci-akce.html",
            "SK" to "citroen.sk/servis-a-udrzba/zvolavacie-akcie.html",
            "HU" to "citroen.hu/karbantartas/visszahivas.html",
            "SI" to "citroen.si/vzdrzevanje/akcije-na-vpoklic.html",
        ),
        Brand.DS to mapOf(
            "SE" to "dsautomobiles.se/service/tjanster/aterkallelsekampanjer.html",
            "DK" to "dsautomobiles.dk/din-ds/service-og-tilbehoer/fabrikskampagner.html",
            "GB" to "dsautomobiles.co.uk/owners/my-ds/recall-campaigns/recall-campaigns.html",
            "FR" to "dsautomobiles.fr/votreds/votreds-et-vous/campagne-de-rappel.html",
            "BE" to "dsautomobiles.be/nl/eigenaars/my-ds/terugroepacties.html",
            "NL" to "dsautomobiles.nl/services-en-onderhoud/my-ds/kwaliteitsverbeteringen.html",
            "DE" to "dsautomobiles.de/mein-ds/ueberblick/rueckrufaktionen.html",
            "CH" to "dsautomobiles.ch/fr/votre-ds/ds-et-vous/campagnes-de-rappel.html",
            "IT" to "dsautomobiles.it/la-tua-auto-ds/my-ds/campagna-di-richiamo.html",
            "ES" to "dsautomobiles.es/propietarios/my-ds/campanas-recuperacion.html",
            "PT" to "dsautomobiles.pt/o-seu-ds/my-ds/campanhas-tecnicas.html",
            "HU" to "dsautomobiles.hu/szolgaltatasok/my-ds/visszahivas.html",
        ),
        Brand.OPEL to mapOf(
            "NO" to "opel.no/service-og-tjenester/garantier-og-vedlikehold/tilbakekallinger.html",
            "SE" to "opel.se/servicetjanster/garanti/aterkallelsekampanjer.html",
            "DK" to "opel.dk/service-og-tilbehoer/garanti-forsikring/check-vin.html",
            "FI" to "opel.fi/huolto-ja-palvelut/takuut-ja-hoito/tarkista-vin.html",
            "IE" to "opel.ie/about-opel/Recalls.html",
            "FR" to "opel.fr/apres-vente/campagne-de-rappel.html",
            "BE" to "opel.be/fr/conducteurs-opel/check-vin.html",
            "DE" to "opel.de/tools/pruefung-deines-fahrzeugs-auf-rueckrufaktionen.html",
            "AT" to "opel.at/service/pruefung-ihres-fahrzeugs-auf-rueckrufaktionen.html",
            "CH" to "opel.ch/de/service-zubehoer/garantie/rueckrufkampagnen.html",
            "IT" to "opel.it/post-vendita/check-vin.html",
            "ES" to "opel.es/mantenimiento-y-servicios/garantias-y-asistencia/comprobar-vin.html",
        ),
        Brand.VAUXHALL to mapOf(
            "GB" to "vauxhall.co.uk/owners/maintenance-and-repair/vehicle-recall-check.html",
        ),
    )

    /** The official page for the brand in the country of the account, or null when none is known. */
    fun page(brand: Brand, country: String): String? = pages[brand]?.get(country.uppercase(Locale.ROOT))?.let { "https://www.$it" }

    /** What the button opens: the official page, otherwise a web search for it. */
    fun url(brand: Brand, country: String): String = page(brand, country) ?: run {
        val name = if (brand == Brand.DS) "DS Automobiles" else brand.display
        val land = Locale("", country).getDisplayCountry(Locale.ENGLISH)
        "https://www.google.com/search?q=" + URLEncoder.encode("$name recall VIN check $land", "UTF-8")
    }
}

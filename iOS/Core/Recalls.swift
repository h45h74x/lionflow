import Foundation

/// The carmaker's own page where a VIN is checked for open recalls. Each brand has one per country, at an address of its own,
/// so they are listed here; only pages that were opened and have the VIN check are in the list. The same list is in the Android app.
enum Recalls {
    private static let pages: [Brand: [String: String]] = [
        .peugeot: [
            "NO": "peugeot.no/din-bil/vedlikehold-din-bil/kontroller-utestaende-innkallingsaksjoner.html",
            "SE": "peugeot.se/servicetjanster/service-och-underhall/aterkallelsekampanjer.html",
            "DK": "peugeot.dk/service-og-tilbehoer/vedligehold-din-bil/tilbagekaldelser.html",
            "GB": "peugeot.co.uk/tools/recall-campaigns.html",
            "IE": "peugeot.ie/owners/maintain-your-car/recall.html",
            "FR": "peugeot.fr/tools/campagnes-de-rappel.html",
            "BE": "peugeot.be/nl/tools/de-terugroepacties.html",
            "LU": "peugeot.lu/tools/campagnes-de-rappel.html",
            "NL": "peugeot.nl/services-en-onderhoud/onderhoud-uw-auto/kwaliteitsverbeteringen.html",
            "DE": "peugeot.de/tools/pruefung-ihres-fahrzeugs-auf-rueckrufaktionen.html",
            "AT": "peugeot.at/service-und-wartung/meinen-peugeot-warten/pruefung-ihres-fahrzeugs-auf-rueckrufaktionen.html",
            "CH": "peugeot.ch/fr/entretien-services/entretien-vehicule/campagnes-de-rappel.html",
            "IT": "peugeot.it/tools/campagne-di-richiamo.html",
            "ES": "peugeot.es/herramientas/verificar-campanas.html",
            "PT": "peugeot.pt/links-uteis/verificar-as-campanhas-de-recuperacao-para-o-seu-veiculo.html",
            "PL": "peugeot.pl/lacza/Kampanie-przywolawcze.html",
            "CZ": "peugeot.cz/majitele-vozu/poprodejni-servis-peugeot/svolavaci-akce.html",
            "SK": "peugeot.sk/servis-a-prislusenstvo/popredajne-sluzby/zvolavacie-akcie.html",
            "HR": "peugeot.hr/vlasnici/opoziv.html",
            "AU": "peugeot.com.au/owners/recall-campaigns.html",
        ],
        .citroen: [
            "NO": "citroen.no/vedlikehold/innkallingsaskjoner.html",
            "SE": "citroen.se/underhall/aterkallelsekampanjer.html",
            "DK": "citroen.dk/service-og-tilbehoer/fabrikskampagner.html",
            "FI": "citroen.fi/huolto/takaisinkutsukampanjat.html",
            "GB": "citroen.co.uk/owners/safety-recall-check.html",
            "IE": "citroen.ie/maintain/recall-campaigns.html",
            "FR": "citroen.fr/entretenir/campagnes-de-rappel.html",
            "BE": "citroen.be/fr/prestations-apres-vente/je-souhaite/campagne-de-rappel.html",
            "LU": "citroen.lu/entretenir/campagnes-de-rappel.html",
            "NL": "citroen.nl/onderhoud/kwaliteitsverbeteringen.html",
            "DE": "citroen.de/wartung-services/rueckrufaktion-pruefung.html",
            "AT": "citroen.at/wartung/rueckrufaktion-pruefung.html",
            "CH": "citroen.ch/de/wartung/recall-campaigns.html",
            "IT": "citroen.it/post-vendita/campagne-di-richiamo.html",
            "ES": "citroen.es/posventa/recall-campaigns.html",
            "PT": "citroen.pt/manutencao/campanhas.html",
            "PL": "citroen.pl/serwis/kampanie-przywolawcze.html",
            "CZ": "citroen.cz/udrzba/svolavaci-akce.html",
            "SK": "citroen.sk/servis-a-udrzba/zvolavacie-akcie.html",
            "HU": "citroen.hu/karbantartas/visszahivas.html",
            "SI": "citroen.si/vzdrzevanje/akcije-na-vpoklic.html",
        ],
        .ds: [
            "SE": "dsautomobiles.se/service/tjanster/aterkallelsekampanjer.html",
            "DK": "dsautomobiles.dk/din-ds/service-og-tilbehoer/fabrikskampagner.html",
            "GB": "dsautomobiles.co.uk/owners/my-ds/recall-campaigns/recall-campaigns.html",
            "FR": "dsautomobiles.fr/votreds/votreds-et-vous/campagne-de-rappel.html",
            "BE": "dsautomobiles.be/nl/eigenaars/my-ds/terugroepacties.html",
            "NL": "dsautomobiles.nl/services-en-onderhoud/my-ds/kwaliteitsverbeteringen.html",
            "DE": "dsautomobiles.de/mein-ds/ueberblick/rueckrufaktionen.html",
            "CH": "dsautomobiles.ch/fr/votre-ds/ds-et-vous/campagnes-de-rappel.html",
            "IT": "dsautomobiles.it/la-tua-auto-ds/my-ds/campagna-di-richiamo.html",
            "ES": "dsautomobiles.es/propietarios/my-ds/campanas-recuperacion.html",
            "PT": "dsautomobiles.pt/o-seu-ds/my-ds/campanhas-tecnicas.html",
            "HU": "dsautomobiles.hu/szolgaltatasok/my-ds/visszahivas.html",
        ],
        .opel: [
            "NO": "opel.no/service-og-tjenester/garantier-og-vedlikehold/tilbakekallinger.html",
            "SE": "opel.se/servicetjanster/garanti/aterkallelsekampanjer.html",
            "DK": "opel.dk/service-og-tilbehoer/garanti-forsikring/check-vin.html",
            "FI": "opel.fi/huolto-ja-palvelut/takuut-ja-hoito/tarkista-vin.html",
            "IE": "opel.ie/about-opel/Recalls.html",
            "FR": "opel.fr/apres-vente/campagne-de-rappel.html",
            "BE": "opel.be/fr/conducteurs-opel/check-vin.html",
            "DE": "opel.de/tools/pruefung-deines-fahrzeugs-auf-rueckrufaktionen.html",
            "AT": "opel.at/service/pruefung-ihres-fahrzeugs-auf-rueckrufaktionen.html",
            "CH": "opel.ch/de/service-zubehoer/garantie/rueckrufkampagnen.html",
            "IT": "opel.it/post-vendita/check-vin.html",
            "ES": "opel.es/mantenimiento-y-servicios/garantias-y-asistencia/comprobar-vin.html",
        ],
        .vauxhall: [
            "GB": "vauxhall.co.uk/owners/maintenance-and-repair/vehicle-recall-check.html",
        ],
    ]

    /** The official page for the brand in the country of the account, or nil when none is known. */
    static func page(_ brand: Brand, _ country: String) -> String? {
        pages[brand]?[country.uppercased()].map { "https://www." + $0 }
    }

    /** What the button opens: the official page, otherwise a web search for it. */
    static func url(_ brand: Brand, _ country: String) -> String {
        if let page = page(brand, country) { return page }
        let name = brand == .ds ? "DS Automobiles" : brand.display
        let land = Locale(identifier: "en_US").localizedString(forRegionCode: country) ?? country
        var parts = URLComponents(string: "https://www.google.com/search")!
        parts.queryItems = [URLQueryItem(name: "q", value: "\(name) recall VIN check \(land)")]
        return parts.string ?? "https://www.google.com/search"
    }
}

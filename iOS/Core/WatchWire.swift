import Foundation
import Combine

// What the Apple Watch app knows and does. This file is part of the watch app, and of the phone app's tests, so the
// two ends of the conversation are tested against each other. It only needs Foundation.

/** One more row chosen on the phone (doors, odometer …). */
struct WatchRow: Equatable {
    var label: String
    var value: String
    /** "doors", "odometer" …; "" from an older phone app. */
    var id: String = ""
}

/** What the phone sends back. Texts arrive already formatted in your language and units. */
struct WatchCar: Equatable {
    var name: String
    var battery: String
    var range: String
    var fuel: Bool
    var locked: Bool?
    var place: String
    var today: String
    var yesterday: String
    var updated: String
    var status: String
    var cars: Int = 1
    /** Parts the user turned off on the phone: distance, lock, flash, preheat, place. */
    var hide: Set<String> = []
    var extras: [WatchRow] = []
    /** The order of the rows, chosen on the phone. */
    var order: [String] = WatchCar.defaultOrder

    /** The rows' order when the phone app is older and doesn't send one. */
    static let defaultOrder = ["distance", "lock", "flash", "preheat", "place", "doors", "odometer", "outside", "service", "garage"]
}

/** The garage door, when one is set up on the phone. `one`: a single Open / close button (ismartgate, Gogogate 2). */
struct WatchGarage: Equatable {
    var state: String
    var one: Bool
}

/** The messages between the watch and the phone: the same paths and answers as the Android watch uses. */
enum WatchWire {
    static let statusPath = "/lionflow/status"
    static let statusReply = "/lionflow/status/reply"
    static let cmdPath = "/lionflow/cmd"
    static let cmdReply = "/lionflow/cmd/reply"

    static func object(_ text: String) -> [String: Any]? {
        guard let data = text.data(using: .utf8) else { return nil }
        return (try? JSONSerialization.jsonObject(with: data)) as? [String: Any]
    }

    /** Text for a key: a missing key is "", and a number or a yes/no is written out. */
    static func string(_ j: [String: Any], _ key: String) -> String {
        guard let v = j[key] else { return "" }
        if let s = v as? String { return s }
        if v is NSNull { return "null" }
        if let n = v as? NSNumber {
            if CFGetTypeID(n) == CFBooleanGetTypeID() { return n.boolValue ? "true" : "false" }
            return n.stringValue
        }
        return ""
    }

    static func bool(_ j: [String: Any], _ key: String, _ fallback: Bool = false) -> Bool {
        guard let v = j[key] else { return fallback }
        if let n = v as? NSNumber, CFGetTypeID(n) == CFBooleanGetTypeID() { return n.boolValue }
        if let s = v as? String {
            if s.lowercased() == "true" { return true }
            if s.lowercased() == "false" { return false }
        }
        return fallback
    }

    static func int(_ j: [String: Any], _ key: String, _ fallback: Int) -> Int {
        guard let v = j[key] else { return fallback }
        if let n = v as? NSNumber, CFGetTypeID(n) != CFBooleanGetTypeID() { return n.intValue }
        if let s = v as? String, let d = Double(s) { return Int(d) }
        return fallback
    }

    static func garage(_ j: [String: Any]) -> WatchGarage? {
        guard let g = j["garage"] as? [String: Any] else { return nil }
        return WatchGarage(state: string(g, "state"), one: bool(g, "one"))
    }

    static func car(_ j: [String: Any]) -> WatchCar {
        var locked: Bool? = nil
        if let v = j["locked"], !(v is NSNull) { locked = bool(j, "locked") }
        var hide = Set<String>()
        for v in j["hide"] as? [Any] ?? [] {
            if let s = v as? String { hide.insert(s) }
        }
        var extras: [WatchRow] = []
        for v in j["extras"] as? [Any] ?? [] {
            if let o = v as? [String: Any] { extras.append(WatchRow(label: string(o, "label"), value: string(o, "value"), id: string(o, "id"))) }
        }
        var order = (j["order"] as? [Any] ?? []).compactMap { $0 as? String }
        order += WatchCar.defaultOrder.filter { !order.contains($0) }
        return WatchCar(name: string(j, "name"), battery: string(j, "battery"), range: string(j, "range"), fuel: bool(j, "fuel"),
                        locked: locked, place: string(j, "place"), today: string(j, "today"), yesterday: string(j, "yesterday"),
                        updated: string(j, "updated"), status: string(j, "status"), cars: int(j, "cars", 1), hide: hide, extras: extras, order: order)
    }
}

/// Talks to LionFlow on the phone. Your sign-in never leaves the phone: the watch only asks, and shows the answers.
@MainActor
final class WatchModel: ObservableObject {
    @Published private(set) var state: WatchCar? = nil
    @Published private(set) var message: String? = nil
    @Published private(set) var busy = false
    @Published private(set) var noPhone = false
    /** The garage door (set up on the phone), also when the car can't be read. */
    @Published private(set) var garage: WatchGarage? = nil

    /** Sends a message to the phone. False when no phone can be reached right now. */
    var send: @MainActor (_ path: String, _ payload: String) -> Bool = { _, _ in false }
    /** Runs something after a number of seconds. */
    var later: @MainActor (_ seconds: Double, _ work: @escaping @MainActor () -> Void) -> Void = { seconds, work in
        Task { @MainActor in
            try? await Task.sleep(nanoseconds: UInt64(seconds * 1_000_000_000))
            work()
        }
    }

    private func post(_ path: String, _ payload: String = "") -> Bool {
        let sent = send(path, payload)
        noPhone = !sent
        return sent
    }

    /** Counts the questions to the phone: a wait that ran out only ends the wait for its own question. */
    private var asks = 0
    /** When the watch started waiting for the phone (nil while it isn't). */
    private var waitingSince: Date?
    /** The time now (a test can set it). */
    var now: () -> Date = { Date() }

    private func begin() -> Int {
        asks += 1
        busy = true
        waitingSince = now()
        return asks
    }

    func refresh() {
        let ask = begin()
        if !post(WatchWire.statusPath) { busy = false }
        // If the phone doesn't answer (closed, or its answer was lost while the watch's screen was off), stop waiting
        // after a while, also when an earlier status is shown: otherwise the buttons would stay grey.
        later(30) {
            if self.busy && self.asks == ask {
                self.busy = false
                if self.state == nil { self.noPhone = true }
            }
        }
    }

    /** Only offered when more than one car is registered on the phone. */
    func nextCar() {
        _ = begin()
        message = nil
        if !post(WatchWire.cmdPath, "nextcar") { busy = false }
    }

    func command(_ cmd: String) {
        _ = begin()
        message = nil
        if !post(WatchWire.cmdPath, cmd) { busy = false }
    }

    /// The watch app is on screen again. The phone answers a command within about two minutes; an answer sent while
    /// the watch's screen was off can be lost, and then the watch would wait for ever with grey buttons. After that
    /// long, stop waiting. Then the car is read again (unless the watch is still waiting for an answer).
    func cameBack() {
        if busy, let since = waitingSince, now().timeIntervalSince(since) > 150 { busy = false }
        if !busy { refresh() }
    }

    /** The phone could not be reached after all (the watch found out a moment after sending). */
    func sendFailed() {
        busy = false
        noPhone = true
    }

    /** A message from the phone. */
    func receive(_ path: String, _ data: String) {
        guard let j = WatchWire.object(data) else { return }
        switch path {
        case WatchWire.statusReply:
            busy = false
            garage = WatchWire.garage(j)
            // The accent colour chosen on the phone.
            if let n = j["accent"] as? NSNumber, n.int64Value != 0 { WatchAccent.argb = n.int64Value }
            if j["error"] != nil {
                message = WatchWire.string(j, "error")
                return
            }
            state = WatchWire.car(j)
        case WatchWire.cmdReply:
            message = WatchWire.string(j, "text")
            if WatchWire.bool(j, "final", true) {
                busy = false
                later(3) { self.refresh() }
            }
        default:
            break
        }
    }
}

/// The watch's own few words, in the language of the watch (the same words as the Android watch app). Everything
/// about the car arrives from the phone, already in the language chosen there.
enum WatchText {
    static let table: [String: [String: String]] = [
        "nb": [
            "Battery": "Batteri", "Fuel": "Drivstoff", "Range": "Rekkevidde", "Today": "I dag", "Yesterday": "I går",
            "Unlock": "Lås opp", "Lock": "Lås", "Flash lights": "Blink", "Pre-heat": "Forvarm", "Car is at": "Bilen står",
            "Refresh": "Oppdater", "Getting car status…": "Henter bilstatus…",
            "Open LionFlow on your phone. The watch gets its data from there.": "Åpne LionFlow på telefonen. Klokka henter dataene derfra.",
            "Unlock the car?": "Låse opp bilen?", "Lock the car?": "Låse bilen?", "Flash the lights?": "Blinke med lysene?",
            "Start pre-heating?": "Starte forvarming?", "Yes": "Ja", "No": "Nei", "Sending to the car…": "Sender til bilen…",
            "Updated %s": "Oppdatert %s", "Switch car": "Bytt bil",
            "Garage door": "Garasjeport", "Open / close": "Åpne / lukk", "Open": "Åpne", "Close": "Lukk", "Cancel": "Avbryt",
        ],
        "fr": [
            "Battery": "Batterie", "Fuel": "Carburant", "Range": "Autonomie", "Today": "Aujourd'hui", "Yesterday": "Hier",
            "Unlock": "Déverrouiller", "Lock": "Verrouiller", "Flash lights": "Feux", "Pre-heat": "Préchauffer",
            "Car is at": "La voiture est à", "Refresh": "Actualiser", "Getting car status…": "Récupération du statut…",
            "Open LionFlow on your phone. The watch gets its data from there.": "Ouvrez LionFlow sur votre téléphone. La montre reçoit ses données depuis celui-ci.",
            "Unlock the car?": "Déverrouiller la voiture ?", "Lock the car?": "Verrouiller la voiture ?",
            "Flash the lights?": "Faire clignoter les feux ?", "Start pre-heating?": "Lancer le préchauffage ?", "Yes": "Oui", "No": "Non",
            "Sending to the car…": "Envoi à la voiture…", "Updated %s": "Mis à jour %s", "Switch car": "Changer de voiture",
            "Garage door": "Porte de garage", "Open / close": "Ouvrir / fermer", "Open": "Ouvrir", "Close": "Fermer", "Cancel": "Annuler",
        ],
        "de": [
            "Battery": "Batterie", "Fuel": "Kraftstoff", "Range": "Reichweite", "Today": "Heute", "Yesterday": "Gestern",
            "Unlock": "Entriegeln", "Lock": "Verriegeln", "Flash lights": "Lichthupe", "Pre-heat": "Vorklimatisieren",
            "Car is at": "Das Auto steht", "Refresh": "Aktualisieren", "Getting car status…": "Status wird abgerufen…",
            "Open LionFlow on your phone. The watch gets its data from there.": "Öffnen Sie LionFlow auf dem Telefon. Die Uhr bekommt ihre Daten von dort.",
            "Unlock the car?": "Auto entriegeln?", "Lock the car?": "Auto verriegeln?", "Flash the lights?": "Lichthupe betätigen?",
            "Start pre-heating?": "Vorklimatisierung starten?", "Yes": "Ja", "No": "Nein",
            "Sending to the car…": "Wird an das Auto gesendet…", "Updated %s": "Aktualisiert %s", "Switch car": "Auto wechseln",
            "Garage door": "Garagentor", "Open / close": "Öffnen / schließen", "Open": "Öffnen", "Close": "Schließen", "Cancel": "Abbrechen",
        ],
        "es": [
            "Battery": "Batería", "Fuel": "Combustible", "Range": "Autonomía", "Today": "Hoy", "Yesterday": "Ayer",
            "Unlock": "Desbloquear", "Lock": "Bloquear", "Flash lights": "Luces", "Pre-heat": "Preacondicionar",
            "Car is at": "El coche está en", "Refresh": "Actualizar", "Getting car status…": "Obteniendo el estado…",
            "Open LionFlow on your phone. The watch gets its data from there.": "Abre LionFlow en tu teléfono. El reloj obtiene los datos de allí.",
            "Unlock the car?": "¿Desbloquear el coche?", "Lock the car?": "¿Bloquear el coche?", "Flash the lights?": "¿Encender las luces?",
            "Start pre-heating?": "¿Iniciar el preacondicionamiento?", "Yes": "Sí", "No": "No",
            "Sending to the car…": "Enviando al coche…", "Updated %s": "Actualizado %s", "Switch car": "Cambiar de coche",
            "Garage door": "Puerta del garaje", "Open / close": "Abrir / cerrar", "Open": "Abrir", "Close": "Cerrar", "Cancel": "Cancelar",
        ],
        "fi": [
            "Battery": "Akku", "Fuel": "Polttoaine", "Range": "Toimintamatka", "Today": "Tänään", "Yesterday": "Eilen",
            "Unlock": "Avaa", "Lock": "Lukitse", "Flash lights": "Vilkuta", "Pre-heat": "Esilämmitä",
            "Car is at": "Auto on", "Refresh": "Päivitä", "Getting car status…": "Haetaan auton tilaa…",
            "Open LionFlow on your phone. The watch gets its data from there.": "Avaa LionFlow puhelimellasi. Kello saa tietonsa sieltä.",
            "Unlock the car?": "Avataanko auton lukitus?", "Lock the car?": "Lukitaanko auto?", "Flash the lights?": "Vilkutetaanko valoja?",
            "Start pre-heating?": "Aloitetaanko esilämmitys?", "Yes": "Kyllä", "No": "Ei",
            "Sending to the car…": "Lähetetään autolle…", "Updated %s": "Päivitetty %s", "Switch car": "Vaihda autoa",
            "Garage door": "Autotallin ovi", "Open / close": "Avaa / sulje", "Open": "Avaa", "Close": "Sulje", "Cancel": "Peruuta",
        ],
        "da": [
            "Battery": "Batteri", "Fuel": "Brændstof", "Range": "Rækkevidde", "Today": "I dag", "Yesterday": "I går",
            "Unlock": "Lås op", "Lock": "Lås", "Flash lights": "Blink", "Pre-heat": "Forvarm",
            "Car is at": "Bilen er ved", "Refresh": "Opdatér", "Getting car status…": "Henter bilens status…",
            "Open LionFlow on your phone. The watch gets its data from there.": "Åbn LionFlow på din telefon. Uret henter sine data derfra.",
            "Unlock the car?": "Låse bilen op?", "Lock the car?": "Låse bilen?", "Flash the lights?": "Blinke med lygterne?",
            "Start pre-heating?": "Starte forvarmning?", "Yes": "Ja", "No": "Nej",
            "Sending to the car…": "Sender til bilen…", "Updated %s": "Opdateret %s", "Switch car": "Skift bil",
            "Garage door": "Garageport", "Open / close": "Åbn / luk", "Open": "Åbn", "Close": "Luk", "Cancel": "Annuller",
        ],
        "pt": [
            "Battery": "Bateria",
            "Fuel": "Combustível",
            "Range": "Autonomia",
            "Today": "Hoje",
            "Yesterday": "Ontem",
            "Unlock": "Destrancar",
            "Lock": "Trancar",
            "Flash lights": "Piscar",
            "Pre-heat": "Pré-aquecer",
            "Car is at": "O carro está em",
            "Refresh": "Atualizar",
            "Getting car status…": "A obter o estado do carro…",
            "Open LionFlow on your phone. The watch gets its data from there.": "Abra o LionFlow no telemóvel. O relógio obtém os dados a partir daí.",
            "Unlock the car?": "Destrancar o carro?",
            "Lock the car?": "Trancar o carro?",
            "Flash the lights?": "Piscar as luzes?",
            "Start pre-heating?": "Iniciar o pré-aquecimento?",
            "Yes": "Sim",
            "No": "Não",
            "Sending to the car…": "A enviar para o carro…",
            "Updated %s": "Atualizado %s",
            "Switch car": "Mudar de carro",
            "Garage door": "Portão da garagem",
            "Open / close": "Abrir / fechar",
            "Open": "Abrir",
            "Close": "Fechar",
            "Cancel": "Cancelar",
        ],
        "pl": [
            "Battery": "Akumulator",
            "Fuel": "Paliwo",
            "Range": "Zasięg",
            "Today": "Dzisiaj",
            "Yesterday": "Wczoraj",
            "Unlock": "Odblokuj",
            "Lock": "Zablokuj",
            "Flash lights": "Mignij",
            "Pre-heat": "Ogrzej",
            "Car is at": "Samochód stoi",
            "Refresh": "Odśwież",
            "Getting car status…": "Pobieranie statusu samochodu…",
            "Open LionFlow on your phone. The watch gets its data from there.": "Otwórz LionFlow na telefonie. Zegarek pobiera dane stamtąd.",
            "Unlock the car?": "Odblokować samochód?",
            "Lock the car?": "Zablokować samochód?",
            "Flash the lights?": "Mignąć światłami?",
            "Start pre-heating?": "Włączyć ogrzewanie wstępne?",
            "Yes": "Tak",
            "No": "Nie",
            "Sending to the car…": "Wysyłanie do samochodu…",
            "Updated %s": "Odświeżono %s",
            "Switch car": "Zmień samochód",
            "Garage door": "Brama garażowa",
            "Open / close": "Otwórz / zamknij",
            "Open": "Otwórz",
            "Close": "Zamknij",
            "Cancel": "Anuluj",
        ],
        "it": [
            "Battery": "Batteria",
            "Fuel": "Carburante",
            "Range": "Autonomia",
            "Today": "Oggi",
            "Yesterday": "Ieri",
            "Unlock": "Sblocca",
            "Lock": "Blocca",
            "Flash lights": "Lampeggia",
            "Pre-heat": "Preriscalda",
            "Car is at": "L'auto è a",
            "Refresh": "Aggiorna",
            "Getting car status…": "Lettura dello stato dell'auto…",
            "Open LionFlow on your phone. The watch gets its data from there.": "Apri LionFlow sul telefono. L'orologio prende i dati da lì.",
            "Unlock the car?": "Sbloccare l'auto?",
            "Lock the car?": "Bloccare l'auto?",
            "Flash the lights?": "Far lampeggiare le luci?",
            "Start pre-heating?": "Avviare il preriscaldamento?",
            "Yes": "Sì",
            "No": "No",
            "Sending to the car…": "Invio all'auto…",
            "Updated %s": "Aggiornato %s",
            "Switch car": "Cambia auto",
            "Garage door": "Porta del garage",
            "Open / close": "Apri / chiudi",
            "Open": "Apri",
            "Close": "Chiudi",
            "Cancel": "Annulla",
        ],
        "hu": [
            "Battery": "Akkumulátor",
            "Fuel": "Üzemanyag",
            "Range": "Hatótáv",
            "Today": "Ma",
            "Yesterday": "Tegnap",
            "Unlock": "Kinyitás",
            "Lock": "Bezárás",
            "Flash lights": "Villogtatás",
            "Pre-heat": "Előfűtés",
            "Car is at": "Az autó itt van:",
            "Refresh": "Frissítés",
            "Getting car status…": "Az autó állapotának lekérése…",
            "Open LionFlow on your phone. The watch gets its data from there.": "Nyisd meg a LionFlow-t a telefonon. Az óra onnan kapja az adatokat.",
            "Unlock the car?": "Kinyitod az autót?",
            "Lock the car?": "Bezárod az autót?",
            "Flash the lights?": "Villogtatod a lámpákat?",
            "Start pre-heating?": "Elindítod az előfűtést?",
            "Yes": "Igen",
            "No": "Nem",
            "Sending to the car…": "Küldés az autónak…",
            "Updated %s": "Frissítve: %s",
            "Switch car": "Autóváltás",
            "Garage door": "Garázskapu",
            "Open / close": "Nyitás / zárás",
            "Open": "Nyitás",
            "Close": "Zárás",
            "Cancel": "Mégse",
        ],
        "cs": [
            "Battery": "Baterie",
            "Fuel": "Palivo",
            "Range": "Dojezd",
            "Today": "Dnes",
            "Yesterday": "Včera",
            "Unlock": "Odemknout",
            "Lock": "Zamknout",
            "Flash lights": "Bliknout světly",
            "Pre-heat": "Předklimatizace",
            "Car is at": "Auto je na místě:",
            "Refresh": "Obnovit",
            "Getting car status…": "Načítání stavu auta…",
            "Open LionFlow on your phone. The watch gets its data from there.": "Otevřete LionFlow v telefonu. Hodinky z něj získávají data.",
            "Unlock the car?": "Odemknout auto?",
            "Lock the car?": "Zamknout auto?",
            "Flash the lights?": "Bliknout světly?",
            "Start pre-heating?": "Spustit předklimatizaci?",
            "Yes": "Ano",
            "No": "Ne",
            "Sending to the car…": "Odesílání do auta…",
            "Updated %s": "Aktualizováno %s",
            "Switch car": "Přepnout auto",
            "Garage door": "Garážová vrata",
            "Open / close": "Otevřít / zavřít",
            "Open": "Otevřít",
            "Close": "Zavřít",
            "Cancel": "Zrušit",
        ],
        "sl": [
            "Battery": "Baterija",
            "Fuel": "Gorivo",
            "Range": "Doseg",
            "Today": "Danes",
            "Yesterday": "Včeraj",
            "Unlock": "Odkleni",
            "Lock": "Zakleni",
            "Flash lights": "Utripni z lučmi",
            "Pre-heat": "Predgrevanje",
            "Car is at": "Avto je na lokaciji:",
            "Refresh": "Osveži",
            "Getting car status…": "Pridobivanje stanja avta…",
            "Open LionFlow on your phone. The watch gets its data from there.": "Odprite LionFlow v telefonu. Ura od tam dobi podatke.",
            "Unlock the car?": "Odklenem avto?",
            "Lock the car?": "Zaklenem avto?",
            "Flash the lights?": "Utripnem z lučmi?",
            "Start pre-heating?": "Zaženem predgrevanje?",
            "Yes": "Da",
            "No": "Ne",
            "Sending to the car…": "Pošiljanje v avto…",
            "Updated %s": "Posodobljeno %s",
            "Switch car": "Zamenjaj avto",
            "Garage door": "Garažna vrata",
            "Open / close": "Odpri / zapri",
            "Open": "Odpri",
            "Close": "Zapri",
            "Cancel": "Prekliči",
        ],
    ]

    /** "nb" for a watch set to Norwegian ("nb-NO", "no", "nn"), "fr" for "fr-CA", and so on. */
    static func languageCode(_ preferred: [String]) -> String {
        let first = (preferred.first ?? "en").lowercased()
        let code = first.split(whereSeparator: { $0 == "-" || $0 == "_" }).first.map { String($0) } ?? "en"
        return code == "no" || code == "nn" ? "nb" : code
    }

    static var language = languageCode(Locale.preferredLanguages)

    static func t(_ english: String) -> String { table[language]?[english] ?? english }

    /** "Updated 3 min ago". */
    static func updated(_ when: String) -> String { t("Updated %s").replacingOccurrences(of: "%s", with: when) }
}

/// The accent colour chosen on the phone (LionFlow's lime until the phone has said otherwise), kept on the watch.
enum WatchAccent {
    static let lime: Int64 = 0xFFC6F36B
    static var argb: Int64 {
        get { (UserDefaults.standard.object(forKey: "lf_watch_accent") as? NSNumber)?.int64Value ?? lime }
        set { UserDefaults.standard.set(NSNumber(value: newValue), forKey: "lf_watch_accent") }
    }
}

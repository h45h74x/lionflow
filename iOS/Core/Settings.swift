import Foundation

struct AppSettings: Equatable {
    var theme = "dark"                // dark | light | system
    var accent = "lime"               // the accent colour: lime, an older named one, or "hue:N" from the slider (see AccentColor)
    var distanceUnit = "km"           // km | mi
    var fuelEconomyUnit = "l100"     // l100 | mpg (imperial gallons)
    var energyEconomyUnit = "per100" // per100 (kWh/100 km) | perkwh (km/kWh); with miles it is always mi/kWh
    var tempUnit = "c"                // c | f
    var autoRefresh = true
    /** Tag trips like ones the user tagged before (same distance and speed). */
    var autoTagTrips = false
    var keepTrips = false             // save the trips downloaded from Peugeot on this phone (the server keeps ~2 months)
    var autoTagRoute = false
    /** Ask for the security code (or Face ID) when the app opens. */
    var appLock = true
    /** On iPad, the menu on the left instead of the right. */
    var menuLeft = false
    /** On a wide screen, the menu as a floating rounded bar instead of a full-height side bar. */
    var menuFloating = false
    var bioUnlock = true
    var remoteConfirm = true
    var remoteBioOnly = true
    /** Allow Siri/Shortcuts to command the car without Face ID (that UI is impossible in an intent). */
    var allowIntentsWithoutConfirm = false
    var rememberMe = true
    var country = "NO"
    var brand = "peugeot"             // peugeot | citroen | ds | opel | vauxhall
    var nobilKey = ""
    var notifyChargeDone = true
    var notifyChargeStopped = true
    var notifyPreheat = true
    var notifyUnlocked = true
    var notifyLowBattery = true
    var notifyService = false
    /** Plug-in reminder: at `plugInAt` (minutes after midnight), if the car isn't plugged in and below `plugInBelowPct`. */
    var notifyPlugIn = false
    var plugInAt = 21 * 60 + 30
    var plugInBelowPct = 40
    var carName = "My Peugeot"
    var wakeOnOpen = true
    /** Smart pre-heat schedule: "" = off, "below" = only when colder than smartTemp, "above" = only when warmer. */
    var smartMode = ""
    var smartTemp = 0
    var smartPlugged = false
    var bgWakeHours = 0
    var bgWakePluggedOnly = false     // Android: the background wake-up only while the car is plugged in (kept for backups)
    var autoUpdate = true
    var chargerSource = "osm"         // osm (free, no key) | nobil (needs key)
    var language = "system"
    var chargeSpeed = "kw"            // kw | range | pct: how charging speed is shown in the status line
    var timeFormat = "system"         // system | 24 | 12
    var carActions = true
    var carVideo = true
    var carVideoSync = true
    var carPlain = false
    var chargeLimitOn = false         // LionFlow stops charging at chargeLimitPct
    var chargeLimitPct = 80
    /** Car is set to charge to 100 % while LionFlow stops it at chargeLimitPct. */
    var chargeForce = false
    /** Only charge between two times (minutes after midnight). */
    var chargeWindowOn = false
    var chargeRightAway = false       // start charging when the car is plugged in and waits for its own scheduled start
    var chargeWindowFrom = 22 * 60
    var chargeWindowTo = 6 * 60
    /** A second "only charge between" window (e.g. cheap hours at midday and at night), used with the first. */
    var chargeWindow2On = false
    var chargeWindow2From = 12 * 60
    var chargeWindow2To = 14 * 60
    /** The days each charging time is used on: ChargeTimes.everyDay, weekdays or weekends. */
    var chargeWindowDays = 0
    var chargeWindow2Days = 0
    var oilChangeMillis: Int64 = 0    // when the engine oil was last changed (plug-in hybrids): counts engine km since
    var serviceKm = 0                 // service interval in km; 0 = default for the car type
    var serviceMonths = 0             // service interval in months; 0 = default
    var routeTracking = false
    var routeBtAddr = ""
    var routeBtName = ""
    var batteryKwh = 0.0              // usable battery size for kW maths; 0 = use what the car reports (else 73)
    /** Home screens (see HomeLayout): the phone's cards in the user's order, and what is hidden on each screen. */
    var homeOrder = ""
    var homeHidden = HomeLayout.phoneHidden
    var watchHidden = HomeLayout.watchHidden
    /** The order of the watch's rows (empty: as they come). */
    var watchOrder = ""
    var carHidden = HomeLayout.carHidden
    /** Notes at the top of Home: the car is being driven, privacy mode is on, fog lights left on. */
    var bannerDriving = true
    var bannerPrivacy = true
    var bannerFog = true
    var fuelPrice = 0.0               // price per litre, in the currency used for charging costs; 0 = not set
    var tankLiters = 0.0              // tank size for fill-up litres; 0 = worked out from the fuel gauge
    var fuelUnitMl = 0.0              // ml per unit of the car's fuel figures (trips and lifetime counter); 0 = worked out

    // Each setting once, by the name it is saved under.
    private static let strings: [(String, WritableKeyPath<AppSettings, String>)] = [
        ("theme", \.theme), ("accent", \.accent), ("dist", \.distanceUnit), ("fuelEconomyUnit", \.fuelEconomyUnit), ("energyEconomyUnit", \.energyEconomyUnit), ("temp", \.tempUnit), ("country", \.country), ("brand", \.brand), ("nobil", \.nobilKey),
        ("carName", \.carName), ("smartMode", \.smartMode), ("chargerSource", \.chargerSource), ("language", \.language), ("timeFormat", \.timeFormat), ("chargeSpeed", \.chargeSpeed),
        ("routeBtAddr", \.routeBtAddr), ("routeBtName", \.routeBtName), ("homeOrder", \.homeOrder), ("homeHidden", \.homeHidden),
        ("watchHidden", \.watchHidden), ("carHidden", \.carHidden), ("watchOrder", \.watchOrder),
    ]
    private static let bools: [(String, WritableKeyPath<AppSettings, Bool>)] = [
        ("auto", \.autoRefresh), ("autoTagTrips", \.autoTagTrips), ("keepTrips", \.keepTrips), ("autoTagRoute", \.autoTagRoute), ("appLock", \.appLock), ("menuLeft", \.menuLeft), ("menuFloating", \.menuFloating), ("bio", \.bioUnlock), ("remoteConfirm", \.remoteConfirm),
        ("remoteBio", \.remoteBioOnly), ("siri", \.allowIntentsWithoutConfirm), ("remember", \.rememberMe), ("nDone", \.notifyChargeDone), ("nStop", \.notifyChargeStopped), ("nHeat", \.notifyPreheat),
        ("nLock", \.notifyUnlocked), ("nLow", \.notifyLowBattery), ("nService", \.notifyService), ("nPlugIn", \.notifyPlugIn), ("wakeOnOpen", \.wakeOnOpen), ("smartPlugged", \.smartPlugged), ("bgWakePluggedOnly", \.bgWakePluggedOnly),
        ("autoUpdate", \.autoUpdate), ("carActions", \.carActions), ("carVideo", \.carVideo), ("carVideoSync", \.carVideoSync), ("carPlain", \.carPlain),
        ("chargeLimitOn", \.chargeLimitOn), ("chargeForce", \.chargeForce), ("chargeWindowOn", \.chargeWindowOn), ("chargeWindow2On", \.chargeWindow2On), ("chargeRightAway", \.chargeRightAway), ("routeTracking", \.routeTracking),
        ("bannerDriving", \.bannerDriving), ("bannerPrivacy", \.bannerPrivacy), ("bannerFog", \.bannerFog),
    ]
    private static let ints: [(String, WritableKeyPath<AppSettings, Int>)] = [
        ("smartTemp", \.smartTemp), ("bgWakeHours", \.bgWakeHours), ("chargeLimitPct", \.chargeLimitPct), ("chargeWindowFrom", \.chargeWindowFrom),
        ("chargeWindowTo", \.chargeWindowTo), ("chargeWindow2From", \.chargeWindow2From), ("chargeWindow2To", \.chargeWindow2To), ("chargeWindowDays", \.chargeWindowDays), ("chargeWindow2Days", \.chargeWindow2Days), ("serviceKm", \.serviceKm), ("serviceMonths", \.serviceMonths),
        ("plugInAt", \.plugInAt), ("plugInBelowPct", \.plugInBelowPct),
    ]
    private static let doubles: [(String, WritableKeyPath<AppSettings, Double>)] = [
        ("batteryKwh", \.batteryKwh), ("fuelPrice", \.fuelPrice), ("tankLiters", \.tankLiters), ("fuelUnitMl", \.fuelUnitMl),
    ]

    init() {}

    /** Reads saved settings; anything missing keeps its default, so a setting added later needs no migration. */
    init(_ j: JSONObject) {
        for (k, kp) in AppSettings.strings where j.has(k) && !j.isNull(k) { self[keyPath: kp] = j.optString(k) }
        for (k, kp) in AppSettings.bools where j.has(k) { self[keyPath: kp] = j.optBoolean(k, self[keyPath: kp]) }
        for (k, kp) in AppSettings.ints where j.has(k) { self[keyPath: kp] = j.optInt(k, self[keyPath: kp]) }
        for (k, kp) in AppSettings.doubles where j.has(k) { self[keyPath: kp] = j.optDouble(k, self[keyPath: kp]) }
        if j.has("oilChangeMillis") { oilChangeMillis = j.optLong("oilChangeMillis", 0) }
    }

    func toJSON() -> JSONObject {
        let j = JSONObject()
        for (k, kp) in AppSettings.strings { j.put(k, self[keyPath: kp]) }
        for (k, kp) in AppSettings.bools { j.put(k, self[keyPath: kp]) }
        for (k, kp) in AppSettings.ints { j.put(k, self[keyPath: kp]) }
        for (k, kp) in AppSettings.doubles { j.put(k, self[keyPath: kp]) }
        j.put("oilChangeMillis", oilChangeMillis)
        return j
    }
}

/** Plain (non-secret) preferences. `onChange` tells the app when a setting changed, so the screens follow at once. */
final class SettingsStore {
    private let p: UserDefaults
    private let lock = NSLock()
    private var state: AppSettings
    var onChange: ((AppSettings) -> Void)?

    /// `firstCountry`: the country picked before anything is saved (the app hands in the phone's region).
    init(_ defaults: UserDefaults = .standard, firstCountry: String = "NO") {
        p = defaults
        let saved = defaults.string(forKey: "settings").flatMap { try? JSONObject($0) }
        var fresh = AppSettings()
        fresh.country = firstCountry
        state = Self.withBrandName(saved.map { AppSettings($0) } ?? fresh)
        Brands.current = Brand.of(state.brand)
    }

    var value: AppSettings { lock.lock(); defer { lock.unlock() }; return state }

    /** Where everything here is kept (the backup reads and writes it, see Backup). */
    var defaults: UserDefaults { p }

    /** Reads the saved settings again (after a backup was put back), and tells the app. */
    func reload() {
        let saved = p.string(forKey: "settings").flatMap { try? JSONObject($0) }
        lock.lock()
        if let j = saved { state = Self.withBrandName(AppSettings(j)) }
        let s = state
        lock.unlock()
        Brands.current = Brand.of(s.brand)
        onChange?(s)
    }

    func update(_ change: (inout AppSettings) -> Void) {
        lock.lock()
        var s = state
        change(&s)
        s = Self.withBrandName(s)
        state = s
        lock.unlock()
        p.set(s.toJSON().toString(), forKey: "settings")
        Brands.current = Brand.of(s.brand)
        onChange?(s)
    }

    private func string(_ key: String, _ fallback: String = "") -> String { p.string(forKey: key) ?? fallback }
    private func long(_ key: String) -> Int64 { (p.object(forKey: key) as? NSNumber)?.int64Value ?? 0 }
    private func setLong(_ key: String, _ v: Int64) { p.set(NSNumber(value: v), forKey: key) }

    // Small non-secret runtime values

    /** The user's own car name, kept while demo mode shows the sample car. */
    var demoPrevName: String { get { string("demoPrevName") } set { p.set(newValue, forKey: "demoPrevName") } }
    /** The brand the app had before the demo, which may show another brand: put back when the demo ends. */
    var demoPrevBrand: String { get { string("demoPrevBrand") } set { p.set(newValue, forKey: "demoPrevBrand") } }
    var lastRefresh: Int64 { get { long("lastRefresh") } set { setLong("lastRefresh", newValue) } }

    /** One photo per car. */
    func photoFor(_ vin: String) -> String? { p.string(forKey: "photo_" + vin) }
    func setPhotoFor(_ vin: String, _ path: String?) { p.set(path, forKey: "photo_" + vin) }

    /** Locally kept service history (the API only knows the next service). */
    var serviceHistoryJson: String { get { string("serviceHistory", "[]") } set { p.set(newValue, forKey: "serviceHistory") } }
    /** Trip tags and which trip has which (see TripTags). */
    var tripTagsJson: String { get { string("tripTags") } set { p.set(newValue, forKey: "tripTags") } }
    /** Trips imported from a CSV file. */
    /// Trips deleted or corrected by hand (see TripEdits).
    var tripEditsJson: String { get { string("tripEdits", "") } set { p.set(newValue, forKey: "tripEdits") } }
    var importedTripsJson: String { get { string("importedTrips", "[]") } set { p.set(newValue, forKey: "importedTrips") } }

    func raw(_ key: String) -> String { string(key) }
    func setRaw(_ key: String, _ v: String) { p.set(v, forKey: key) }

    /** Schedules just sent to the car, shown until the server's status catches up ({"time":..,"programs":[..]}). */
    var pendingPrograms: String { get { string("pendingPrograms") } set { p.set(newValue, forKey: "pendingPrograms") } }
    /** Start time of the charging session LionFlow already stopped at the limit (so it only stops once). */
    var limitStoppedFor: Int64 { get { long("limitStoppedFor") } set { setLong("limitStoppedFor", newValue) } }
    /** Charge-limit attempts this session: "session,attempts,lastTryMillis,gaveUp". */
    var limitState: String { get { string("limitState") } set { p.set(newValue, forKey: "limitState") } }

    /** The user's own answer to "is this a mild hybrid?", when the car's data gets it wrong. Nil = go by the data. */
    func mildHybridOverride(_ vin: String) -> Bool? {
        switch p.string(forKey: "mildHybridOverride_" + vin) {
        case "true": return true
        case "false": return false
        default: return nil
        }
    }
    func setMildHybridOverride(_ vin: String, _ enabled: Bool?) {
        p.set(enabled.map { $0 ? "true" : "false" }, forKey: "mildHybridOverride_" + vin)
    }

    /// The car has been seen plugged in or charging (so it is not a 48 V mild hybrid).
    func plugInSeen(_ vin: String) -> Bool { p.bool(forKey: "plugInSeen_" + vin) }
    func setPlugInSeen(_ vin: String) { p.set(true, forKey: "plugInSeen_" + vin) }

    /// The name saved for the car `vin`; an untouched "My Peugeot" is read in that car's own `brand` (not the open account's).
    func nameFor(_ vin: String, _ brand: Brand = Brands.current) -> String? { p.string(forKey: "carName_" + vin).map { Self.brandName($0, brand) } }

    /// True when a car other than `vin` has `name` saved as its name (the name in use belongs to that car, not to `vin`).
    func nameOfOtherCar(_ vin: String, _ name: String) -> Bool {
        p.dictionaryRepresentation().contains { k, v in k.hasPrefix("carName_") && k != "carName_" + vin && (v as? String) == name }
    }

    /// The name a car gets before anyone names it is "My Peugeot" (the app started as a Peugeot app). On a Citroën,
    /// DS, Opel or Vauxhall account that untouched name becomes "My Vauxhall" and so on; a name typed by the user
    /// stays. The same as in the Android app.
    static func withBrandName(_ s: AppSettings) -> AppSettings {
        var out = s
        out.carName = brandName(s.carName, Brand.of(s.brand))
        return out
    }

    static func brandName(_ name: String, _ brand: Brand) -> String {
        name == "My Peugeot" && brand != .peugeot ? "My " + brand.display : name
    }
    func setNameFor(_ vin: String, _ name: String) { p.set(name, forKey: "carName_" + vin) }

    /** Last status snapshot used by the background notifier to detect changes. */
    var notifySnapshot: String { get { string("notifySnapshot", "{}") } set { p.set(newValue, forKey: "notifySnapshot") } }

    /** Signed-in accounts (one per carmaker login). The first one has id "" so its stored keys keep working. */
    struct Account: Equatable {
        var id: String
        var brand: String
        var country: String
    }

    func accounts() -> [Account] {
        guard let raw = p.string(forKey: "accounts"), let a = try? JSONArray(raw) else {
            let s = value
            return [Account(id: "", brand: s.brand, country: s.country)]
        }
        return a.objects().map { Account(id: $0.optString("id"), brand: $0.optString("brand"), country: $0.optString("country")) }
    }

    func saveAccounts(_ list: [Account]) {
        let a = JSONArray()
        for it in list { a.put(JSONObject().put("id", it.id).put("brand", it.brand).put("country", it.country)) }
        p.set(a.toString(), forKey: "accounts")
    }

    var activeAccount: String { get { string("activeAccount") } set { p.set(newValue, forKey: "activeAccount") } }

    func clearPersonal() {
        p.removeObject(forKey: "lastRefresh")
        p.removeObject(forKey: "notifySnapshot")
    }

    /** True once per install: the first time the app runs. */
    func firstRun() -> Bool {
        if p.bool(forKey: "installed") { return false }
        p.set(true, forKey: "installed")
        return true
    }
}

extension AppSettings {
    /// How electric consumption is shown: "km" (kWh/100 km), "kmkwh" (km/kWh) or "mi" (mi/kWh). See `EnergyEconomy`.
    var energyUnit: String { EnergyEconomy.mode(distanceUnit, energyEconomyUnit) }
}

import Foundation
import Combine

enum Phase: Equatable { case loading, signedOut, setupRemote, locked, ready }

struct ServiceEntry: Equatable {
    var title: String
    var note: String
    var dateMillis: Int64
}

/** The brand and country a sign-in found no car for. */
struct NoCar: Equatable {
    var brand: String
    var country: String
}

/** Everything the screens show. One value: a screen never sees half of a change. */
struct UiState: Equatable {
    var phase = Phase.loading
    var tab = AppTab.home
    var busy = false
    var signingIn = false
    var vehicle: Vehicle? = nil
    var status: VehicleStatus? = nil
    /** The carmaker has no live status for this car (common on older petrol/diesel cars); trips etc. still work. */
    var statusMissing = false
    /** The carmaker says "no car" for a car it knew before (a problem on its side): the last data stays on screen. */
    var carUnreachable = false
    /** Sign-in found no car for this brand and country: the sign-in page offers another country. */
    var noCar: NoCar? = nil
    var refreshing = false
    var reloadingVehicles = false
    var lastRefresh: Int64 = 0
    var now: Int64 = nowMillis()
    var weather: Weather? = nil
    var myLat: Double? = nil
    var myLon: Double? = nil
    var chargers: [Charger] = []
    var chargerError: String? = nil
    var trips: [Trip] = []
    var tripsLoading = false
    var serviceHistory: [ServiceEntry] = []
    var commandInProgress: String? = nil
    var commandProgress: String? = nil
    var message: String? = nil
    var smsSent = false
    var setupError: String? = nil
    var photoPath: String? = nil
    var vehicles: [Vehicle] = []
    /** Warnings the car itself reports (tyre pressure, a lamp …). */
    var alerts: [CarAlert] = []
}

struct AppError: Error, LocalizedError {
    let message: String
    init(_ message: String) { self.message = message }
    var errorDescription: String? { message }
}

/// The parts the app is built from: settings, the Keychain, the carmaker's API and remote control. Made once when
/// the app starts. The things only a phone can do (where am I, the widget) are handed in as closures, so the same
/// code runs in the tests without a phone.
final class AppServices {
    let settings: SettingsStore
    let secure: SecureStore
    let api: StellantisApi
    let remote: RemoteControl
    /** Demo mode's own small stores: which sample car, and its throw-away charging log. */
    let demo: KeyValueStore
    let demoLog: KeyValueStore
    let cacheDir: URL
    let filesDir: URL

    var version = "0.1.0"
    /** "iOS 17.2 · iPhone15,2": for the technical details of a bug report. */
    var system = ""
    var lastKnownLocation: () -> (lat: Double, lon: Double)? = { nil }
    /** The usual drop-in prices at fast chargers (the Android app's charge_prices.json), for the trip planner. */
    var pricesJson = "{}"
    /** Told when there is a fresh status (or none any more): the widget and the watch show it. */
    var statusChanged: (VehicleStatus?) -> Void = { _ in }
    var weather: (Double, Double) async throws -> Weather = { lat, lon in try await WeatherApi.forecast(lat, lon) }
    var chargersNear: (Double, Double) async throws -> [Charger] = { lat, lon in try await OsmChargers.near(lat, lon) }
    var chargersInBox: (Double, Double, Double, Double) async throws -> [Charger] = { s, w, n, e in try await OsmChargers.inBox(s, w, n, e) }
    var address: (Double, Double) async -> String? = { lat, lon in try? await Geocoder.reverse(lat, lon) }

    /// `knownInstall`: the app's settings file was already there when it started. Then this is never treated as a
    /// new install, even if the settings can't be read (iOS can start the app in the background before that works),
    /// so the sign-in is never wiped by mistake.
    init(defaults: UserDefaults, secrets: SecretBackend, log: KeyValueStore, demo: KeyValueStore, demoLog: KeyValueStore, cacheDir: URL, filesDir: URL,
         knownInstall: Bool = false, firstCountry: String = "NO") {
        settings = SettingsStore(defaults, firstCountry: firstCountry)
        // What is in the Keychain outlives the app being deleted: a fresh install starts clean.
        if !knownInstall && settings.firstRun() { SecureStore(secrets).wipeAll() }
        L10n.setPreference(settings.value.language)
        TimeFmt.setPreference(settings.value.timeFormat)
        secure = SecureStore(secrets)
        secure.profile = settings.activeAccount
        api = StellantisApi(secure, settings)
        remote = RemoteControl(api, secure)
        remote.low12V = { Battery12.lowNow() }
        self.demo = demo
        self.demoLog = demoLog
        self.cacheDir = cacheDir
        self.filesDir = filesDir
        let vin = api.cachedVehicle()?.vin
        ChargePower.start(log, settings, vin)
        ChargeLog.savedChargers = { try? String(contentsOf: cacheDir.appendingPathComponent("chargers.json"), encoding: .utf8) }
        ChargeLog.start(log, vin)
        // "Remember me" off: start every cold launch signed out.
        if !settings.value.rememberMe && api.isSignedIn {
            remote.forget()
            api.signOut()
        }
        let log = remote
        for door in GarageDoor.all { door.start(defaults, secrets) { log.addLog($0) } }
    }
}

/// The app's state and everything the screens can ask for: a port of the Android app's view model, function by
/// function, so both apps do the same thing in the same order.
@MainActor
final class AppModel: ObservableObject {
    let services: AppServices
    private var api: StellantisApi { services.api }
    /** The fuel counter unit (ml) worked out from the trips, for the fuel settings. */
    var autoFuelUnitMl: Double? { api.autoFuelUnitMl }
    private var remote: RemoteControl { services.remote }
    var settings: SettingsStore { services.settings }

    @Published private(set) var ui = UiState()
    /** The settings as they are now. Screens read this, and change them with `update`. */
    @Published private(set) var prefs: AppSettings
    /** "@Home", "@" and a known charger's name, or a street address for where the car is parked. */
    @Published private(set) var parkedAt: String? = nil
    /** True when the brand's server said "no trips" on the first call: then the trips list explains it. */
    @Published var tripsNone = false
    /** A setting to scroll to and flash when the Settings tab opens (set by `openSetting`). */
    @Published var focusSetting: String? = nil
    /** Screenshots: demo without the "Demo mode" banner. */
    @Published var hideDemoBanner = false
    /** Counts up when the trip tags or the charging log change, so the screens that show them draw again. */
    @Published private(set) var dataVersion = 0

    /** Trip tags (kept on the phone). */
    let tags: TripTags

    /** How long a simulated command takes in demo mode (tests set 0). */
    var demoCommandNanos: UInt64 = 1_200_000_000
    /** The pauses before reading the car again after a command, in milliseconds. */
    var refreshSoonMillis: [UInt64] = [3_000, 30_000, 90_000]

    private var ticker: Task<Void, Never>?
    private let vehicleMetadataLock = AsyncLock()
    private var brandingAttempts = Set<String>()
    private var tripsDays = 30
    private var serverRetries = 0
    private var alertsAt: Int64 = 0
    private var alertsVin = ""
    private var alertsOff = Set<String>()
    // What the user just asked for, kept until the car's status catches up (the carmaker's server lags behind).
    private var holdPrecond: (want: Bool, until: Int64)?
    private var holdLock: LockHold?

    /// The holds belong to the car a command went to: gone when another car or account is shown.
    private func forgetHolds() {
        holdPrecond = nil
        holdLock = nil
    }
    private var parkedKey = ""
    private var addressCache: [String: String] = [:]

    /** The trip planner on the Map tab (fully electric cars). Kept here, so a plan survives switching tabs. */
    private(set) lazy var planner: Planner = Planner(
        settings: services.settings, pricesJson: services.pricesJson,
        status: { [weak self] in self?.ui.status },
        trips: { [weak self] in self?.ui.trips ?? [] },
        myPos: { [weak self] in
            if let loc = self?.services.lastKnownLocation() { return (loc.lat, loc.lon) }
            if let la = self?.ui.myLat, let lo = self?.ui.myLon { return (la, lo) }
            return nil
        })

    static let noRemote = "Peugeot doesn't offer remote control for this car to LionFlow. Check that remote commands (like pre-heating) work in the MyPeugeot app and that remote services are activated there (they need a subscription from the car brand, see Settings). You can still skip and use LionFlow for status, charging and trips."

    init(_ services: AppServices) {
        self.services = services
        let store = services.settings
        prefs = store.value
        tags = TripTags(load: { store.tripTagsJson }, save: { store.tripTagsJson = $0 })
        ui.lastRefresh = store.lastRefresh
        ui.photoPath = curPhoto()
        ui.serviceHistory = loadHistory()
        // These are called from whatever thread the change happens on: each one comes back to the main thread.
        store.onChange = { @Sendable [weak self] _ in Task { @MainActor in self?.syncPrefs() } }
        tags.onChange = { @Sendable [weak self] in Task { @MainActor in self?.dataVersion += 1 } }
        ChargeLog.onChange = { @Sendable [weak self] in Task { @MainActor in self?.dataVersion += 1 } }
        services.remote.onUnsupported = { @Sendable [weak self] in Task { @MainActor in self?.dataVersion += 1 } }
        let address = services.address
        ChargeLog.addressLookup = { @Sendable lat, lon in await address(lat, lon) }
        decideStartPhase()
    }

    // MARK: Settings

    /** Changes settings; the screens follow at once. */
    func update(_ change: (inout AppSettings) -> Void) {
        let before = settings.value
        settings.update(change)
        let after = settings.value
        if after.language != before.language { L10n.setPreference(after.language) }
        if after.timeFormat != before.timeFormat { TimeFmt.setPreference(after.timeFormat) }
        prefs = after
    }

    private func syncPrefs() {
        let now = settings.value
        if now != prefs { prefs = now }
    }

    var remoteReady: Bool { remote.isSetUp || isDemo }
    /** Demo mode: a sample car, no account. */
    var isDemo: Bool { Demo.isOn(services.demo) }
    /** False when the carmaker has no remote-services link for this car: then setup isn't offered at all. */
    var remotePossible: Bool { api.customerId != nil || remote.isSetUp || isDemo }
    var hasPin: Bool { remote.hasPin }

    func commandLog() -> String {
        let lines = remote.log.joined(separator: "\n")
        return energyLog() + (lines.isEmpty ? "No commands sent since the app was opened." : lines)
    }

    private static func stamp(_ millis: Int64) -> String {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "yyyy-MM-dd HH:mm"
        return f.string(from: Date(timeIntervalSince1970: Double(millis) / 1000))
    }

    /// Technical details for a bug report: app, phone, car model and the latest car data and errors. No position,
    /// names, e-mail, VIN or account ids: those are left out or blanked.
    func techDetails() -> String {
        let st = ui.status
        let s = settings.value
        var sb = "LionFlow \(services.version) (iOS)\n"
        sb += "\(services.system)\n"
        sb += "Language \(L10n.lang) · \(TimeZone.current.identifier)\n"
        if let v = ui.vehicle { sb += "Car: \(v.brand) · \(v.motorization) · model code \(v.vin.prefix(8))\n" }
        if let st = st {
            func num(_ d: Double?) -> String { d.map { JSONValue.javaDouble($0) } ?? "null" }
            let pct = st.batteryPct.map { String(JSONValue.javaInt($0)) } ?? "null"
            sb += "Energy \(st.energyType) · battery \(pct) % · capacity \(num(st.capacityKwh)) kWh · residual \(num(st.residualKwh))\n"
            sb += "Charging \(st.chargingStatus ?? "null") · \(st.chargeType ?? "null") · plugged \(st.plugged) · preheat \(st.preconditioningOn) · ignition \(st.ignition ?? "null")\n"
            sb += "Car reported \(st.updatedAtMillis.map { AppModel.stamp($0) } ?? "null")\n"
            sb += "Locked \(st.locked.map { String($0) } ?? "null") · locks reported \(LockHold.doorsAt(st).map { AppModel.stamp($0) } ?? "without a time")\n"
            sb += "GPS signal \(st.signalQuality.map { String($0) } ?? "null")\n"
        }
        sb += "Remote control set up: \(remoteReady)\n"
        sb += "Trips: \(ui.trips.count) shown, server none-found \(tripsNone), logged from the car \(CarTrips.list().count)\n\n"
        sb += commandLog()
        return AppModel.scrub(sb)
    }

    /** Blanks anything that could point to a person or place: coordinates, VINs, e-mails, ids and tokens. */
    static func scrub(_ text: String) -> String {
        let rules: [(String, String)] = [
            ("[A-Za-z0-9_.+-]+@[A-Za-z0-9_-]+\\.[A-Za-z0-9_.]+", "[e-mail]"),
            ("\\b[A-HJ-NPR-Z0-9]{17}\\b", "[VIN]"),
            ("-?\\b[0-9]{1,3}\\.[0-9]{4,}\\b", "[pos]"),
            ("(?i)bearer\\s+\\S+", "Bearer [token]"),
            ("\\b[A-Za-z0-9_-]{24,}\\b", "[id]"),
        ]
        var out = text
        for (pattern, with) in rules {
            guard let re = try? NSRegularExpression(pattern: pattern) else { continue }
            out = re.stringByReplacingMatches(in: out, range: NSRange(location: 0, length: (out as NSString).length), withTemplate: NSRegularExpression.escapedTemplate(for: with))
        }
        return out
    }

    /** What the car reports about battery and fuel, word for word: for finding out why a level shows wrong. */
    private func energyLog() -> String {
        guard let raw = ui.status?.raw else { return "" }
        var sb = "LionFlow \(services.version) · car energy data\n"
        if let energies = raw.optJSONArray("energies") ?? raw.optJSONArray("energy") {
            for e in energies.objects() {
                let electric = e.optJSONObject("extension")?.optJSONObject("electric")
                let ch = electric?.optJSONObject("charging")
                let load = electric?.optJSONObject("battery")?.optJSONObject("load")
                func any(_ o: JSONObject, _ k: String) -> String { o.opt(k)?.javaString ?? "null" }
                sb += "\(e.optString("type")): level=\(any(e, "level")) autonomy=\(any(e, "autonomy")) updated=\(e.optString("updatedAt"))"
                if let ch = ch { sb += " plugged=\(any(ch, "plugged")) status=\(ch.optString("status"))" }
                if let load = load { sb += " capacity=\(any(load, "capacity")) residual=\(any(load, "residual"))" }
                sb += "\n"
            }
        } else {
            sb += "no energies in the answer (it has: \(raw.keys().sorted().joined(separator: ", ")))\n"
        }
        let hist = ChargePower.history()
        if !hist.isEmpty {
            sb += "\nlast car reports (newest first):\n"
            for h in hist { sb += h + "\n" }
        }
        return sb + "\n"
    }

    /** The car's own fuel figures for the newest trips, word for word: for finding out which units a car sends them in. */
    static func fuelFigures(_ trips: [JSONObject], max: Int = 4) -> String {
        func fuelOf(_ t: JSONObject) -> JSONObject? { t.optJSONArray("energyConsumptions")?.objects().first { $0.optString("type") == "Fuel" } }
        func any(_ o: JSONObject, _ k: String) -> String { o.opt(k)?.javaString ?? "null" }
        let newest = trips.filter { fuelOf($0) != nil }.sorted { ($0.str("startedAt") ?? "") > ($1.str("startedAt") ?? "") }.prefix(max)
        return newest.compactMap { t -> String? in
            guard let f = fuelOf(t) else { return nil }
            return "\(String((t.str("startedAt") ?? "?").prefix(16))) \(any(t, "distance")) km consumption=\(any(f, "consumption")) avg=\(any(f, "avgConsumption"))"
        }.joined(separator: " | ")
    }

    // MARK: Trip tags

    func tagTrip(_ t: Trip, _ tagId: String?) {
        tags.set(t, tagId, nil)
        if tagId != nil { autoTagNow() }
    }

    func editTag(_ id: String, _ name: String, _ color: Int, _ from: TagPlace?, _ to: TagPlace?) {
        tags.edit(id, name, color, from, to)
        autoTagNow()
    }

    func setAutoTag(_ on: Bool) {
        update { $0.autoTagTrips = on }
        if on { autoTagNow() } else { tags.clearAuto() }
    }

    /** Trips are matched by distance and speed here: the iPhone app doesn't record routes. */
    private func autoTagNow() {
        if !settings.value.autoTagTrips { return }
        tags.autoTag(ui.trips, nil)
    }

    /** Makes sure trips this far back are loaded (for statistics over a longer time). */
    func ensureTrips(_ days: Int) { if days > tripsDays && !ui.tripsLoading { loadTrips(days) } }

    // MARK: Start

    private func decideStartPhase() {
        if isDemo { showDemo(); return }
        if !api.isSignedIn {
            ui.phase = .signedOut
            return
        }
        ui.vehicle = api.cachedVehicle()
        ui.vehicles = api.cachedVehicles()
        // The app is locked with the security code (or Face ID) once remote control is set up,
        // unless that is turned off in Settings. Remote actions ask on their own.
        ui.phase = remote.hasPin && settings.value.appLock ? .locked : .ready
        if ui.phase == .ready { onUnlocked() }
    }

    func openSetting(_ key: String) { focusSetting = key; setTab(.settings) }

    func setTab(_ t: AppTab) { if Caps.tab(t, ui.status) { ui.tab = t } }

    /** Switch to another car on the account. Each car keeps its own name, charging log and range learning. */
    func selectVehicle(_ v: Vehicle) {
        let old = ui.vehicle
        if old?.vin == v.vin { return }
        if let o = old { settings.setNameFor(o.vin, settings.value.carName) }
        api.selectedVin = v.vin
        update { $0.carName = self.settings.nameFor(v.vin) ?? ("My " + Brands.current.display) }
        settings.pendingPrograms = ""
        ChargeLog.setVin(v.vin)
        ChargePower.setVin(v.vin)
        services.statusChanged(nil)
        unreachableRetry?.cancel()
        unreachableRetries = 0
        ui.vehicle = v
        ui.status = nil
        ui.carUnreachable = false
        ui.alerts = []
        ui.photoPath = photo(v.vin)
        ui.trips = []
        ui.tripsLoading = false
        ui.refreshing = false
        tripsNone = false
        forgetHolds()
        refresh()
    }

    // MARK: Several accounts / brands

    struct GarageAccount: Equatable, Identifiable {
        var id: String
        var brand: Brand
        var signedIn: Bool
        var cars: [Vehicle]
        var selectedVin: String?
        var active: Bool
    }

    /** Every signed-in account with its cars, for the car list. */
    func garage() -> [GarageAccount] {
        let active = settings.activeAccount
        let list = settings.accounts().map { a in
            GarageAccount(id: a.id, brand: Brand.of(a.brand), signedIn: api.isSignedInTo(a.id),
                          cars: a.id == active ? ui.vehicles : api.cachedVehiclesOf(a.id), selectedVin: api.selectedVinOf(a.id), active: a.id == active)
        }.filter { $0.signedIn || $0.active }
        // The same car can be on two accounts (shared with family) or listed twice: show each car once, from the open account first.
        var seen = Set<String>()
        var out: [GarageAccount] = []
        for var acc in stableSorted(list, by: { $0.active && !$1.active }) {
            acc.cars = acc.cars.filter { seen.insert($0.vin).inserted }
            if !acc.cars.isEmpty || acc.active { out.append(acc) }
        }
        return out
    }

    /** Name of a car on any account. */
    func garageName(_ acc: GarageAccount, _ v: Vehicle) -> String {
        if acc.active && v.vin == ui.vehicle?.vin { return settings.value.carName }
        return settings.nameFor(v.vin, acc.brand) ?? (acc.brand.display + " …" + String(v.vin.suffix(4)))
    }

    func hasSeveralCars() -> Bool { garage().reduce(0) { $0 + $1.cars.count } > 1 }

    /** Open the car `vin` on account `id` (switching account if needed). */
    func switchTo(_ id: String, _ vin: String?) {
        if isDemo { return }
        if id == settings.activeAccount && (vin == nil || vin == ui.vehicle?.vin) { return }
        guard let target = settings.accounts().first(where: { $0.id == id }) else { return }
        if id == settings.activeAccount {
            if let v = ui.vehicles.first(where: { $0.vin == vin }) { selectVehicle(v) }
            return
        }
        stopTicker()
        // An account that was started but never signed in is dropped when leaving it.
        if !api.isSignedIn && !api.signInUnreadable { settings.saveAccounts(settings.accounts().filter { $0.id != self.settings.activeAccount }) }
        let car = api.isSignedInTo(id) ? api.cachedVehiclesOf(id).first(where: { vin == nil || $0.vin == vin }) : nil
        if let car = car {
            activate(id, car)
        } else {
            api.switchProfile(id)
            settings.activeAccount = id
            update { $0.brand = target.brand; $0.country = target.country }
        }
        resyncFromStore()
    }

    /// The watch's "Switch car": the next car becomes the one in use, across accounts, in the order of the car list.
    /// Only what is stored changes, and the screens read it again (as when the Android watch switches car).
    func switchToNextCar() {
        if isDemo { return }
        guard let next = Garage.next(services) else { return }
        stopTicker()
        activate(next.accountId, next.vehicle)
        resyncFromStore()
    }

    /** Make a car on another account the one in use. */
    private func activate(_ accountId: String, _ car: Vehicle) {
        if let cur = api.cachedVehicle() { settings.setNameFor(cur.vin, settings.value.carName) }
        var brand = Brands.current
        if accountId != settings.activeAccount {
            remote.disconnect()
            api.switchProfile(accountId)
            settings.activeAccount = accountId
            if let acc = settings.accounts().first(where: { $0.id == accountId }) {
                brand = Brand.of(acc.brand)
                update { $0.brand = acc.brand; $0.country = acc.country }
            }
        }
        api.selectedVin = car.vin
        settings.pendingPrograms = ""
        update { $0.carName = self.settings.nameFor(car.vin, brand) ?? ("My " + brand.display) }
        ChargeLog.setVin(car.vin)
        ChargePower.setVin(car.vin)
        services.statusChanged(nil)
    }

    /** Re-read the active car from storage (after the widget or watch switched it). */
    private func resyncFromStore() {
        stopTicker()
        forgetHolds()
        var fresh = UiState()
        fresh.photoPath = curPhoto()
        fresh.serviceHistory = loadHistory()
        ui = fresh
        decideStartPhase()
    }

    /** Called when the app comes forward: another surface may have changed the car. */
    private func syncIfSwitchedElsewhere() {
        if isDemo || ui.phase == .signedOut { return }
        guard let v = api.cachedVehicle() else { return }
        if v.vin != ui.vehicle?.vin { resyncFromStore() }
    }

    /// The photo of a car: its file name is kept in the settings, and the file in the app's own folder (the
    /// folder's full path changes when the app is updated, so only the name is saved).
    private func photo(_ vin: String) -> String? {
        guard let name = settings.photoFor(vin), !name.isEmpty else { return nil }
        let file = services.filesDir.appendingPathComponent((name as NSString).lastPathComponent)
        return FileManager.default.fileExists(atPath: file.path) ? file.path : nil
    }

    /// For an action that first waits for the user: it runs only if the car it was asked for is still on screen.
    func forShownCar(_ action: @escaping () -> Void) -> () -> Void {
        let vin = ui.vehicle?.vin
        return {
            // Only two known, different cars are a switch: one that wasn't read yet is not.
            if let a = vin, let b = self.ui.vehicle?.vin, a != b { self.toast("The car was switched. Tap again.") } else { action() }
        }
    }

    private func curPhoto() -> String? { api.cachedVehicle().flatMap { photo($0.vin) } }

    /** Start signing in to another account (maybe another brand). The current one stays signed in. */
    func addAccount() {
        if isDemo { return }
        let list = settings.accounts()
        let highest = list.compactMap { $0.id.hasPrefix("a") ? Int($0.id.dropFirst()) : Int($0.id) }.max() ?? 1
        let id = "a\(highest + 1)"
        if let v = ui.vehicle { settings.setNameFor(v.vin, settings.value.carName) }
        remote.disconnect()
        stopTicker()
        forgetHolds()
        let s = settings.value
        let active = settings.activeAccount
        var saved = list.map { $0.id == active ? SettingsStore.Account(id: $0.id, brand: s.brand, country: s.country) : $0 }
        saved.append(SettingsStore.Account(id: id, brand: s.brand, country: s.country))
        settings.saveAccounts(saved)
        api.switchProfile(id)
        settings.activeAccount = id
        services.statusChanged(nil)
        var fresh = UiState()
        fresh.phase = .signedOut
        fresh.photoPath = curPhoto()
        fresh.serviceHistory = loadHistory()
        ui = fresh
    }

    /** True while adding another account: lets the sign-in screen offer "back to my cars". */
    func canCancelSignIn() -> Bool {
        let active = settings.activeAccount
        return settings.accounts().contains { $0.id != active && api.isSignedInTo($0.id) }
    }

    func cancelSignIn() {
        let active = settings.activeAccount
        guard let other = settings.accounts().first(where: { $0.id != active && api.isSignedInTo($0.id) }) else { return }
        switchTo(other.id, nil)
    }

    func vehicleName(_ v: Vehicle) -> String {
        if v.vin == ui.vehicle?.vin { return settings.value.carName }
        return settings.nameFor(v.vin) ?? (Brands.current.display + " …" + String(v.vin.suffix(4)))
    }

    func mildHybridOverride(_ v: Vehicle) -> Bool? { settings.mildHybridOverride(v.vin) }

    func setMildHybridOverride(_ enabled: Bool?) {
        guard let vehicle = ui.vehicle else { return }
        if settings.mildHybridOverride(vehicle.vin) == enabled { return }
        let before = api.isMildHybrid(vehicle)
        settings.setMildHybridOverride(vehicle.vin, enabled)
        updateMildHybridStatus(reloadTrips: before != api.isMildHybrid(vehicle))
        if enabled == nil && vehicle.needsBranding && !brandingAttempts.contains(api.profile + "|" + vehicle.vin) { refresh() }
        objectWillChange.send()
    }

    private func updateMildHybridStatus(reloadTrips: Bool = true) {
        let current = ui
        guard let vehicle = current.vehicle else { return }
        if let previous = current.status {
            var status = api.parseStatus(vehicle, previous.raw)
            status.kmToService = previous.kmToService
            status.daysToService = previous.daysToService
            ui.status = status
            if !Caps.tab(ui.tab, status) { ui.tab = .home }
            services.statusChanged(status)
        }
        if reloadTrips && !current.trips.isEmpty && !current.tripsLoading { loadTrips() }
    }

    func vehicleKind(_ v: Vehicle) -> String { v.kind(settings.mildHybridOverride(v.vin)) }

    /** Reload the car list (e.g. after adding a car in the carmaker's app). */
    func reloadVehicles() {
        if ui.reloadingVehicles { return }
        ui.reloadingVehicles = true
        let profile = api.profile
        Task {
            do {
                try await self.vehicleMetadataLock.withLock {
                    if profile != self.api.profile { return }
                    let all: [Vehicle]
                    do {
                        all = try await self.api.vehicles(checkSelectedBranding: true)
                    } catch let e as ApiException {
                        if !e.noData { throw e }
                        // A car that was found before: the carmaker has lost track of it for a while, the country is not the problem.
                        self.toast(self.ui.vehicle != nil || !self.api.cachedVehicles().isEmpty
                            ? "Peugeot can't find your car right now. That is on Peugeot's side and usually passes by itself. Your cars stay as they were."
                            : "\(Brands.current.display) says no car is available on this account for the country you chose")
                        return
                    }
                    if profile != self.api.profile { return }
                    let vehicle = self.api.pick(all)
                    if let v = vehicle { self.brandingAttempts.insert(profile + "|" + v.vin) }
                    self.applyVehicleMetadata(all, vehicle)
                }
            } catch is CancellationError {
            } catch {
                if profile == self.api.profile { self.toast("Couldn't load your cars — \(Http.describe(error))") }
            }
            if profile == self.api.profile { self.ui.reloadingVehicles = false }
        }
    }

    private func applyVehicleMetadata(_ all: [Vehicle], _ vehicle: Vehicle?) {
        let previous = ui.vehicle
        ui.vehicles = all
        ui.vehicle = vehicle
        if previous?.vin != vehicle?.vin { forgetHolds() }
        if let v = vehicle, let p = previous, p.vin == v.vin, vehicleKind(v) != vehicleKind(p) { updateMildHybridStatus() }
    }

    func clearMessage() { ui.message = nil }
    private func toast(_ m: String) { ui.message = m }
    func toastText(_ m: String) { toast(m) }

    // MARK: Sign in

    func authorizeUrl() -> String { api.authorizeUrl() }
    /** The address scheme the carmaker's sign-in page sends its answer to (mymap, mymacsdk …). */
    var redirectScheme: String { api.cfg.scheme }

    func handleRedirect(_ url: URL) {
        let items = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems ?? []
        func param(_ name: String) -> String? { items.first { $0.name == name }?.value }
        guard let code = param("code") else {
            toast(param("error_description") ?? "Sign-in was cancelled")
            return
        }
        ui.signingIn = true
        ui.noCar = nil
        Task {
            do {
                let before = self.api.customerId
                try await self.api.exchangeCode(code)
                do { _ = try await self.api.loadUserInfo() } catch let e as AuthExpiredException { throw e } catch {}
                // Remote control kept from before the sign-in ended belongs to that account only.
                if let b = before, let now = self.api.customerId, now != b { self.remote.forget() }
                // Some accounts answer "No vehicle found" (404 / 40400) when the car isn't available to third-party apps: not a failed sign-in.
                var none = false
                var all: [Vehicle] = []
                do {
                    all = try await self.api.vehicles()
                } catch let e as ApiException {
                    if !e.noData { throw e }
                    none = true
                }
                // Signing in again to an account that had cars: the carmaker sometimes loses track of them for a while. Keep them.
                if none {
                    let kept = self.api.cachedVehicles()
                    if !kept.isEmpty {
                        all = kept
                        none = false
                        self.remote.addLog("sign-in: Peugeot found no car right now, keeping the cars from before")
                    }
                }
                if none {
                    // No car for this brand and country: stay on the sign-in page, where another country can be tried.
                    let s = self.settings.value
                    self.remote.addLog("sign-in: no car for \(s.brand) in \(s.country)")
                    var next = self.ui
                    next.signingIn = false
                    next.noCar = NoCar(brand: s.brand, country: s.country)
                    self.ui = next
                    return
                }
                self.finishSignIn(all)
            } catch {
                self.ui.signingIn = false
                self.toast("Sign-in failed — \(Http.describe(error))")
            }
        }
    }

    /** Signed in, with the account's cars (none when it has none): save the account and open the app. */
    private func finishSignIn(_ all: [Vehicle], withoutCar: Bool = false) {
        let keepRemote = remote.isSetUp
        let v = api.pick(all)
        let cur = settings.activeAccount
        let accs = settings.accounts()
        let s = settings.value
        let mine = SettingsStore.Account(id: cur, brand: s.brand, country: s.country)
        settings.saveAccounts(accs.contains { $0.id == cur } ? accs.map { $0.id == cur ? mine : $0 } : accs + [mine])
        if let v = v {
            ChargeLog.setVin(v.vin)
            ChargePower.setVin(v.vin)
            // A car on a newly added account doesn't take the name of the car that was open before (a second car showed the first one's name).
            let brand = Brand.of(s.brand)
            let kept = settings.nameOfOtherCar(v.vin, s.carName) ? nil : s.carName
            let name = settings.nameFor(v.vin, brand) ?? kept ?? ("My " + brand.display)
            if name != s.carName { update { $0.carName = name } }
        }
        var next = ui
        next.vehicle = v
        next.vehicles = all
        next.signingIn = false
        next.noCar = nil
        next.phase = keepRemote ? .ready : .setupRemote
        next.photoPath = v.flatMap { self.photo($0.vin) }
        ui = next
        if keepRemote {
            remote.addLog("signed in again · remote control kept")
            onUnlocked()
        }
        if v == nil && !withoutCar { toast("No car found on this account — add it in the MyPeugeot app first") }
    }

    /** After "no car for this country": go on into the app anyway (the map and the trip planner work without a car). */
    func continueWithoutCar() {
        if ui.noCar == nil || !api.isSignedIn { ui.noCar = nil; return }
        finishSignIn([], withoutCar: true)
    }

    func requestSms() {
        ui.busy = true
        ui.setupError = nil
        Task {
            do {
                if self.api.customerId == nil {
                    _ = try? await self.api.loadUserInfo()
                    if self.api.customerId == nil {
                        self.remote.addLog("SMS code: no customer id from Peugeot, not sent")
                        self.ui.busy = false
                        self.ui.setupError = AppModel.noRemote
                        return
                    }
                }
                try await self.api.requestSmsCode()
                self.remote.addLog("SMS code: Peugeot accepted the request (it sends the SMS)")
                self.ui.busy = false
                self.ui.smsSent = true
            } catch {
                let code = (error as? ApiException)?.code
                self.remote.addLog("SMS code: not sent · \(code.map(String.init) ?? "-") · \(Http.describe(error))")
                self.ui.busy = false
                self.ui.setupError = (code == 400 || code == 403) ? AppModel.noRemote : "Couldn't send the SMS — \(Http.describe(error))"
            }
        }
    }

    func activateRemote(_ sms: String, _ pin: String) {
        ui.busy = true
        ui.setupError = nil
        Task {
            do {
                try await self.remote.activate(sms, pin)
                self.ui.busy = false
                self.ui.phase = .ready
                self.toast("Remote control is ready")
                self.onUnlocked()
            } catch {
                self.ui.busy = false
                self.ui.setupError = "Activation failed — \(Http.describe(error))"
            }
        }
    }

    func skipRemoteSetup() {
        ui.phase = .ready
        onUnlocked()
    }

    // MARK: Demo

    /// Try the app without an account: a sample car with made-up data. `kind` is the sample car to show:
    /// "electric", "hybrid" (plug-in) or "fuel" (petrol or diesel). `brand` is the brand id whose names the app
    /// uses while the demo runs (nil keeps the one already picked).
    func startDemo(_ kind: String = "electric", _ brand: String? = nil) {
        Demo.setOn(services.demo, true)
        Demo.choose(services.demo, kind)
        Demo.reset()
        settings.demoPrevName = settings.value.carName
        settings.demoPrevBrand = settings.value.brand
        update {
            $0.carName = "Demo car"
            if let b = brand { $0.brand = b }
        }
        showDemo()
    }

    private func showDemo() {
        Demo.load(services.demo)
        ChargeLog.enterDemo(services.demoLog, Demo.VIN, Demo.sessions(), Demo.places())
        let now = nowMillis()
        try? FileManager.default.removeItem(at: services.cacheDir.appendingPathComponent("demo_photo.jpg"))
        let car = Demo.vehicle
        var next = ui
        next.phase = .ready
        next.photoPath = nil
        next.vehicle = car
        next.vehicles = [car]
        next.status = Demo.status()
        next.trips = Demo.trips()
        next.lastRefresh = now
        next.now = now
        ui = next
        startTicker()
        loadLocationAndWeather()
    }

    func exitDemo() {
        Demo.setOn(services.demo, false)
        ChargeLog.exitDemo()
        let prev = settings.demoPrevName
        // The demo may have shown another brand: go back to the account's own, or its server is asked as the wrong brand.
        let saved = settings.demoPrevBrand
        let brand = saved.isEmpty ? settings.value.brand : saved
        settings.demoPrevBrand = ""
        update {
            $0.brand = brand
            $0.carName = prev.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "My " + Brand.of(brand).display : prev
        }
        resyncFromStore()
    }

    func openRemoteSetup() {
        ui.phase = .setupRemote
        ui.smsSent = false
        ui.setupError = nil
    }

    /**
     * Peugeot ended the sign-in. Keep remote control set up: after signing in again to the same account there is no
     * new SMS code or security code to enter.
     */
    private func sessionExpired() {
        toast("Your Peugeot session expired — please sign in again")
        stopTicker()
        let remote = self.remote
        Task.detached { remote.disconnect() }
        api.forgetSignIn()
        forgetHolds()
        var fresh = UiState()
        fresh.phase = .signedOut
        fresh.photoPath = curPhoto()
        fresh.serviceHistory = loadHistory()
        ui = fresh
    }

    func signOut() {
        if isDemo { exitDemo(); return }
        remote.forget()
        for v in api.cachedVehicles() { try? FileManager.default.removeItem(at: lastStatusFile(v.vin)) }
        api.signOut()
        settings.clearPersonal()
        forgetHolds()
        services.statusChanged(nil)
        stopTicker()
        // Other accounts stay signed in: go to one of them, if there is one.
        let gone = settings.activeAccount
        let rest = settings.accounts().filter { $0.id != gone }
        if !rest.isEmpty {
            settings.saveAccounts(rest)
            let next = rest.first { self.api.isSignedInTo($0.id) } ?? rest[0]
            api.switchProfile(next.id)
            settings.activeAccount = next.id
            update { $0.brand = next.brand; $0.country = next.country }
            var fresh = UiState()
            fresh.photoPath = curPhoto()
            fresh.serviceHistory = loadHistory()
            ui = fresh
            if let v = api.cachedVehicle() {
                update { $0.carName = self.settings.nameFor(v.vin, Brand.of(next.brand)) ?? ("My " + Brand.of(next.brand).display) }
                ChargeLog.setVin(v.vin)
                ChargePower.setVin(v.vin)
            }
            decideStartPhase()
            return
        }
        var fresh = UiState()
        fresh.phase = .signedOut
        fresh.photoPath = curPhoto()
        fresh.serviceHistory = loadHistory()
        ui = fresh
    }

    // MARK: Lock

    func checkPin(_ pin: String) -> Bool { remote.checkPin(pin) }

    func unlock() {
        ui.phase = .ready
        onUnlocked()
    }

    private func onUnlocked() {
        maybeAutoRefresh(force: ui.status == nil)
        warmUpRemote()
        startTicker()
        loadLocationAndWeather()
    }

    // MARK: Refresh

    /** Called when the app comes to the foreground. */
    func onForeground() {
        syncIfSwitchedElsewhere()
        if ui.phase == .ready {
            maybeAutoRefresh(force: false)
            startTicker()
            warmUpRemote()
        }
    }

    private func warmUpRemote() {
        if !remote.isSetUp { return }
        Task {
            await self.remote.warmUp()
            // If the car looks asleep, start waking it now so the first command is quick.
            let st = self.ui.status
            var stale = true
            if let at = st?.updatedAtMillis { stale = nowMillis() - at > 5 * 60_000 }
            if self.settings.value.wakeOnOpen && stale && st?.moving != true {
                let profile = self.api.profile
                let vin = self.ui.vehicle?.vin
                _ = await self.remote.preWake(minIntervalMs: 10 * 60_000, onAwake: { @Sendable in
                    self.refreshAfterWake(profile: profile, vin: vin)
                })
            }
        }
    }

    /** Reads the car again after a pause. Safe to call from any thread. */
    /// The car got the wake-up. It then sends fresh data to the carmaker's server, which can take from a few seconds to
    /// about a minute: read again after 4, 14, 34 and 74 seconds, until the data is new.
    nonisolated private func refreshAfterWake(profile: String, vin: String?, manual: Bool = false) {
        let sent = nowMillis()
        Task { @MainActor in
            for (i, d) in [UInt64(4_000), 10_000, 20_000, 40_000].enumerated() {
                try? await Task.sleep(nanoseconds: d * 1_000_000)
                guard !Task.isCancelled, profile == self.api.profile, vin == self.ui.vehicle?.vin else { return }
                if i > 0 && (self.ui.status?.updatedAtMillis ?? 0) >= sent - 15_000 { return }
                self.refresh()
            }
            if manual {
                try? await Task.sleep(nanoseconds: 10_000_000_000)
                if !Task.isCancelled && profile == self.api.profile && vin == self.ui.vehicle?.vin &&
                    !self.ui.refreshing && (self.ui.status?.updatedAtMillis ?? 0) < sent - 15_000 {
                    self.toast("No newer report from the car yet. Showing the latest available data.")
                }
            }
        }
    }

    nonisolated private func refreshIn(_ millis: UInt64) {
        Task { @MainActor in
            try? await Task.sleep(nanoseconds: millis * 1_000_000)
            self.refresh()
        }
    }

    /** Called the moment a remote-action button is tapped, before Face ID or the code confirms it. */
    func prewakeForAction() {
        if remote.isSetUp { Task { _ = await self.remote.preWake(minIntervalMs: 2 * 60_000) } }
    }

    func onBackground() {
        stopTicker()
        if ui.commandInProgress == nil {
            let remote = self.remote
            Task.detached { remote.disconnect() }
        }
    }

    private func stopTicker() {
        ticker?.cancel()
        ticker = nil
    }

    private func startTicker() {
        if ticker != nil { return }
        ticker = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 15_000_000_000)
                guard let self = self, !Task.isCancelled else { return }
                self.ui.now = nowMillis()
                self.maybeAutoRefresh(force: false)
                self.followCharging()
            }
        }
    }

    /// While the car charges and the app is open, the battery level keeps up: many cars send no new report while
    /// they charge until they are asked. With "Wake car when app opens" on, the car is woken for a fresh report when
    /// the last one is over 5 minutes old, at most every 10 minutes (the car is plugged in, so this costs its 12 V
    /// battery nothing worth counting).
    private func followCharging() {
        guard let st = ui.status, let at = st.updatedAtMillis else { return }
        if isDemo || !remote.isSetUp || !settings.value.wakeOnOpen || !st.isCharging || st.moving { return }
        if nowMillis() - at < 5 * 60_000 { return }
        let profile = api.profile
        let vin = ui.vehicle?.vin
        Task { _ = await self.remote.preWake(minIntervalMs: 10 * 60_000, onAwake: { @Sendable in self.refreshAfterWake(profile: profile, vin: vin) }) }
    }

    /** At most once per 5 minutes, and only while the app is open. */
    private func maybeAutoRefresh(force: Bool) {
        let since = nowMillis() - settings.lastRefresh
        if force || (settings.value.autoRefresh && since >= 5 * 60_000) { refresh() }
    }

    private func refreshVehicleBranding(_ vehicle: Vehicle, _ profile: String) async throws -> Vehicle {
        try await vehicleMetadataLock.withLock {
            let selected = self.ui.vehicle
            if profile != self.api.profile || (selected != nil && selected!.vin != vehicle.vin) { return vehicle }
            let current = selected ?? vehicle
            if !current.needsBranding || self.settings.mildHybridOverride(current.vin) != nil
                || !self.brandingAttempts.insert(profile + "|" + current.vin).inserted { return current }
            let all: [Vehicle]
            do {
                all = try await self.api.vehicles(checkSelectedBranding: true)
            } catch let e as AuthExpiredException {
                throw e
            } catch let e as CancellationError {
                throw e
            } catch {
                return current
            }
            let active = self.ui.vehicle
            if profile != self.api.profile || (active != nil && active!.vin != current.vin) { return current }
            let updated = all.first { $0.vin == current.vin } ?? current
            self.applyVehicleMetadata(all, updated)
            return updated
        }
    }

    /// The refresh button: reads the carmaker's server now, and (with remote control set up) asks the car itself
    /// for a fresh report, then reads again when it has answered. This is the manual way to wake the car; "Wake
    /// car when app opens" in Settings does the same by itself. Pulling down to refresh and the widget only read the
    /// server. Not while the 12 V battery is low.
    func refreshNow() {
        refresh()
        if isDemo || !remote.isSetUp || ui.status?.moving == true { return }
        if remote.low12V() != nil {
            toast("The 12 V battery is low, so LionFlow didn't wake the car. Showing the latest available car data.")
            return
        }
        let profile = api.profile
        let vin = ui.vehicle?.vin
        Task {
            _ = await self.remote.preWake(minIntervalMs: 60_000, force: true, spare12V: true, onUnsupported: { @Sendable in
                Task { @MainActor in
                    if profile == self.api.profile && vin == self.ui.vehicle?.vin {
                        self.toast("This car does not support the wake-up command. Showing the latest available car data.")
                    }
                }
            }, onAwake: { @Sendable in
                self.refreshAfterWake(profile: profile, vin: vin, manual: true)
            })
        }
    }

    /** Warnings from the car: optional, so a failure here never disturbs the refresh. At most every 10 minutes. */
    private func loadAlerts(_ v: Vehicle) {
        let now = nowMillis()
        if alertsOff.contains(v.vin) || (now - alertsAt < 10 * 60_000 && v.vin == alertsVin) { return }
        alertsAt = now
        alertsVin = v.vin
        let profile = api.profile
        Task {
            do {
                let list = CarAlert.parse(try await self.api.alerts(v))
                if profile == self.api.profile && self.ui.vehicle?.vin == v.vin { self.ui.alerts = list }
            } catch is CancellationError {
            } catch {
                self.remote.addLog("warnings: " + Http.describe(error))
                // A car or account the server refuses this for isn't asked again until the app restarts.
                if let e = error as? ApiException, (400...499).contains(e.code) { self.alertsOff.insert(v.vin) }
            }
        }
    }

    /// Some petrol cars send no fuel level in their status, but their trips say how full the tank was at the end:
    /// then the newest trip's number is shown (it is what the car reported when it was last switched off).
    func withTripFuel(_ st: VehicleStatus, _ trips: [Trip]) -> VehicleStatus {
        if st.energyType != "Fuel" || st.batteryPct != nil { return st }
        guard let t = trips.filter({ $0.fuelEndPct != nil }).max(by: { ($0.endMillis ?? $0.startMillis ?? 0) < ($1.endMillis ?? $1.startMillis ?? 0) }) else { return st }
        var out = st
        out.batteryPct = t.fuelEndPct
        out.fuelPct = t.fuelEndPct
        return out
    }

    /** For the background refresh (the home-screen widget): reads the car once and waits until that is done.
     *  Returns false when nothing was read (the app is locked, still loading, or already busy). */
    @discardableResult
    func refreshInBackground() async -> Bool {
        if isDemo || ui.phase != .ready || ui.refreshing { return false }
        ui.refreshing = true
        inBackground = true
        await readCar()
        inBackground = false
        return true
    }

    /// While reading the car in the background a failed sign-in check never signs out: the app tries again when it
    /// is opened (signing out throws the saved sign-in away for good).
    private var inBackground = false

    /** Just the car's position and heading, for the map while the car drives (the rest comes with `refresh`). */
    func refreshPosition() async {
        if isDemo { return }
        guard let v = ui.vehicle, let pos = try? await api.lastPosition(v),
              let c = pos.optJSONObject("geometry")?.optJSONArray("coordinates") else { return }
        let lon = c.optDouble(0), lat = c.optDouble(1)
        if lat.isNaN || lon.isNaN { return }
        let h = pos.optJSONObject("properties")?.optDouble("heading") ?? .nan
        guard var st = ui.status else { return }
        st.lat = lat
        st.lon = lon
        if !h.isNaN, h >= 0, h <= 360 { st.heading = h }
        if let q = Signal.quality(pos.optJSONObject("properties")) { st.signalQuality = q }
        ui.status = st
    }

    func refresh() {
        if ui.refreshing { return }
        if isDemo {
            let now = nowMillis()
            var next = ui
            next.status = Demo.status()
            next.lastRefresh = now
            next.now = now
            ui = next
            return
        }
        ui.refreshing = true
        Task { await self.readCar() }
    }

    private var refreshRun = 0 // the newest read; an older one changes nothing

    private func readCar() async {
        refreshRun += 1
        let run = refreshRun
        let profile = api.profile
        defer { if run == refreshRun && ui.refreshing && api.profile == profile { ui.refreshing = false } }
        do {
            var cached = ui.vehicle
            if cached == nil { cached = try await api.currentVehicle() }
            guard let first = cached else { throw AppError("No car on this account") }
            let v = try await refreshVehicleBranding(first, profile)
            if profile != api.profile || (ui.vehicle != nil && ui.vehicle!.vin != v.vin) { return }
            var missing = false
            var raw: JSONObject
            do {
                raw = try await api.status(v)
            } catch let e as ApiException {
                if !e.noData { throw e }
                // The carmaker sometimes loses track of a car for a while and answers "no car". For a car that has had
                // live status, keep showing the last data and try again by itself.
                if run != refreshRun || keepLastStatus(v, profile) { return }
                missing = true
                remote.addLog("status: the server has no live status for this car (\(e.code))")
                // No live status for this car: carry on with just what we know (trips, service) so the app is still usable.
                raw = api.blankStatus(v)
            }
            var maint: JSONObject? = nil
            do {
                maint = try await api.maintenance(v)
            } catch let e as ApiException {
                if !missing { throw e }
            }
            // Reloading the cars can finish while the status request is on its way.
            let selected = ui.vehicle ?? v
            if run != refreshRun || profile != api.profile || selected.vin != v.vin { return }
            let st = withTripFuel(applyHolds(ChargePower.record(api.parseStatus(selected, raw, maint))), ui.trips)
            let now = nowMillis()
            settings.lastRefresh = now
            serverRetries = 0
            unreachableRetries = 0
            unreachableRetry?.cancel()
            if !missing { saveLastStatus(selected.vin, raw, maint) }
            services.statusChanged(st)
            var next = ui
            next.vehicle = selected
            next.status = st
            next.statusMissing = missing
            next.carUnreachable = false
            next.refreshing = false
            next.lastRefresh = now
            next.now = now
            if !Caps.tab(next.tab, st) { next.tab = .home }
            ui = next
            if ui.trips.isEmpty && !ui.tripsLoading { loadTrips() }
            if !missing { loadAlerts(selected) }
            chargeRightAwayIfWaiting(st)
            chargeWindowIfNeeded(st)
        } catch is CancellationError {
        } catch let e as AuthExpiredException {
            if run != refreshRun || profile != api.profile { return }
            ui.refreshing = false
            remote.addLog("signed out by Peugeot: \(e.detail)")
            if inBackground { return }
            sessionExpired()
        } catch {
            if run != refreshRun || profile != api.profile { return }
            ui.refreshing = false
            let msg = Http.describe(error)
            remote.addLog("refresh failed: \(msg)")
            if let e = error as? ApiException, (502...504).contains(e.code) {
                // The brand's servers are down or busy: say so once in plain words and try again by itself.
                if serverRetries == 0 { toast(tr("Peugeot's servers are down or busy right now (error \(e.code)). Your car is fine. LionFlow will try again in a minute.")) }
                if serverRetries < 3 {
                    serverRetries += 1
                    refreshIn(60_000 * UInt64(serverRetries))
                }
            } else if let e = error as? ApiException, e.noData, ui.vehicle == nil {
                // No car yet, and the server says "No vehicle found" (40400): the car isn't reachable for apps,
                // usually because its connected services aren't active. Say that instead of the bare error.
                toast(tr("Peugeot finds no car on this account that apps can reach. This usually means the car's connected services aren't active yet: check them in MyPeugeot. Once they are, the car shows up here by itself."))
            } else {
                toast("Couldn't update — \(msg)")
            }
        }
    }

    private var unreachableRetries = 0
    /** The last thing LionFlow's charging times tried ("stop" or "start"), when, and how often in a row. */
    private var windowTry: (what: String, at: Int64, tries: Int)?
    private var unreachableRetry: Task<Void, Never>? = nil

    private func lastStatusFile(_ vin: String) -> URL {
        services.filesDir.appendingPathComponent("last_status_" + vin.filter { $0.isLetter || $0.isNumber } + ".json")
    }

    /** The last live status the car had, kept on the phone for when the carmaker can't find the car for a while. */
    private func saveLastStatus(_ vin: String, _ raw: JSONObject, _ maint: JSONObject?) {
        let text = JSONObject().put("status", raw).put("maint", maint).toString()
        let url = lastStatusFile(vin)
        Task.detached(priority: .utility) { try? text.write(to: url, atomically: true, encoding: .utf8) }
    }

    private func lastStatus(_ v: Vehicle) -> VehicleStatus? {
        guard let text = try? String(contentsOf: lastStatusFile(v.vin), encoding: .utf8),
              let j = try? JSONObject(text), let raw = j.optJSONObject("status") else { return nil }
        return api.parseStatus(v, raw, j.optJSONObject("maint"))
    }

    /// The carmaker said "no car" for `v`. When the car has had live status (on screen now, or kept on the phone), that
    /// is a problem on the carmaker's side, not a car without live data: keep the last data with a note, and try again
    /// by itself (after 2, 4, 8, 16 and 30 minutes). False when there is nothing to keep.
    private func keepLastStatus(_ v: Vehicle, _ profile: String) -> Bool {
        let shown = (ui.vehicle?.vin == v.vin && !ui.statusMissing) ? ui.status : nil
        guard let keep = shown ?? lastStatus(v).map({ withTripFuel($0, ui.trips) }) else { return false }
        remote.addLog("status: Peugeot can't find the car right now, showing the last data")
        var next = ui
        if next.vehicle == nil { next.vehicle = v }
        next.status = keep
        next.statusMissing = false
        next.carUnreachable = true
        next.refreshing = false
        next.now = nowMillis()
        ui = next
        if ui.trips.isEmpty && !ui.tripsLoading { loadTrips() }
        unreachableRetry?.cancel()
        if unreachableRetries < 6 {
            let wait = UInt64(min(2 << unreachableRetries, 30)) * 60_000
            unreachableRetries += 1
            unreachableRetry = Task { @MainActor [weak self] in
                try? await Task.sleep(nanoseconds: wait * 1_000_000)
                guard let self = self, !Task.isCancelled, self.api.profile == profile else { return }
                self.refresh()
            }
        }
        return true
    }

    // MARK: Remote commands

    /** When the car last answered "pre-heating is already running" to a start. */
    private var precondAlreadyOnAt: Int64 = 0

    /**
     * The car refuses "start pre-heating" when it is already pre-heating (e.g. started by a schedule), even while its
     * report still says off. That answer is newer than the report, so pre-heating is shown as on for a while.
     */
    private func precondAlreadyOn(_ label: String, _ reason: String) -> Bool {
        guard label == "Pre-heating", reason.hasPrefix("Pre-heating is already running") else { return false }
        precondAlreadyOnAt = nowMillis()
        holdPrecond = (true, precondAlreadyOnAt + 15 * 60_000)
        remote.addLog("Pre-heating: the car says it is already running, shown as on")
        if var st = ui.status {
            st.preconditioningOn = true
            ui.status = st
        }
        toast(tr("Pre-heating is already running"))
        return true
    }

    private func applyHolds(_ st: VehicleStatus) -> VehicleStatus {
        let now = nowMillis()
        var out = st
        if let h = holdPrecond {
            if now > h.until || st.preconditioningOn == h.want { holdPrecond = nil } else { out.preconditioningOn = h.want }
        }
        if let h = holdLock {
            if h.holds(st, now: now) { out.locked = h.want } else { holdLock = nil }
        }
        return out
    }

    private func refreshSoon() {
        let pauses = refreshSoonMillis
        Task {
            for d in pauses {
                try? await Task.sleep(nanoseconds: d * 1_000_000)
                self.refresh()
            }
        }
    }

    func runCommand(_ label: String, optimistic: @escaping @MainActor (VehicleStatus) -> VehicleStatus = { $0 },
                    _ block: @escaping @MainActor (Tracker) async -> CommandResult) {
        if isDemo {
            // Simulated: nothing is sent, the sample car just changes.
            if ui.commandInProgress != nil { return }
            ui.commandInProgress = label
            ui.commandProgress = "Sending…"
            Task {
                try? await Task.sleep(nanoseconds: self.demoCommandNanos)
                Demo.apply(label)
                self.holdPrecond = nil
                self.holdLock = nil
                var next = self.ui
                next.commandInProgress = nil
                next.commandProgress = nil
                next.status = next.status.map { optimistic($0) }
                self.ui = next
                self.toast("\(label) — done (demo)")
            }
            return
        }
        if !remote.isSetUp {
            toast("Set up remote control first (Settings › Security)")
            return
        }
        if let busy = ui.commandInProgress {
            remote.addLog("\(label): not sent, \(busy) is still running")
            toast(L10n.tr("Wait until {0} is done").replacingOccurrences(of: "{0}", with: L10n.tr(busy)))
            return
        }
        remote.addLog("▶ \(label)")
        ui.commandInProgress = label
        ui.commandProgress = "Sending…"
        let car = remote.target()     // what comes back belongs to this car, not to one picked meanwhile
        Task {
            let tracker = Tracker(
                onProgress: { @Sendable p in Task { @MainActor in if self.ui.commandInProgress == label { self.ui.commandProgress = p } } },
                // Arrives later only when we stopped waiting at "delivered".
                onFinal: { @Sendable r in
                    Task { @MainActor in
                        let onCar = self.remote.selected(car) != nil
                        if case .failed(let reason) = r, onCar, self.precondAlreadyOn(label, reason) {
                            // Shown as on; nothing else to do.
                        } else if case .failed(let reason) = r {
                            if onCar {
                                self.holdPrecond = nil
                                self.holdLock = nil
                            }
                            self.remote.addLog("\(label) failed: \(reason)")
                            self.toast("\(label) didn't go through: \(reason)")
                        } else {
                            self.remote.addLog("\(label): done (the car confirmed)")
                        }
                        self.refreshIn(2_000)
                    }
                })
            let r = await block(tracker)
            switch r {
            case .success, .delivered:
                // Show the result straight away; the real status follows.
                var next = self.ui
                next.commandInProgress = nil
                next.commandProgress = nil
                if self.remote.selected(car) != nil { next.status = next.status.map { optimistic($0) } }
                self.ui = next
                self.remote.addLog(r == .delivered ? "\(label): the car got it" : "\(label): done")
                self.toast(r == .delivered ? "\(label) — the car got it" : "\(label) — done")
                self.refreshSoon()
            case .failed(let reason):
                self.ui.commandInProgress = nil
                self.ui.commandProgress = nil
                if self.remote.selected(car) != nil {
                    if self.precondAlreadyOn(label, reason) { break }
                    self.holdPrecond = nil
                    self.holdLock = nil
                }
                self.remote.addLog("\(label) failed: \(reason)")
                // A sentence with a translation ("{0} didn't go through: {1}"), so it shows in the app's language.
                self.toast("\(label) didn't go through: \(reason)")
            }
        }
    }

    /// Set by tests only, to answer for the car.
    var sendLock: (@MainActor (Bool, Tracker) async -> CommandResult)?
    var sendPreconditioning: (@MainActor (Bool, JSONObject, Tracker) async -> CommandResult)?

    func lockCar(_ lock: Bool) {
        runCommand(lock ? "Lock" : "Unlock", optimistic: { st in
            self.holdLock = LockHold(want: lock, since: nowMillis())
            var s = st
            s.locked = lock
            return s
        }) { p in
            if let send = self.sendLock { return await send(lock, p) }
            return await self.remote.lock(lock, p)
        }
    }

    func horn() { runCommand("Horn") { p in await self.remote.horn(p) } }
    /// Whether the car takes this command (as far as is known): buttons for those it doesn't are left out.
    func supports(_ service: String) -> Bool { remote.supports(service) }
    func lights() { runCommand("Flash lights") { p in await self.remote.lights(p) } }

    func preconditioning(_ on: Bool) {
        // No battery limit here: some plug-in hybrids refuse pre-heating below about 50 %, others don't (it works in the
        // official app at 39 % on some cars). The car decides, and its answer is shown.
        runCommand(on ? "Pre-heating" : "Stop pre-heating", optimistic: { st in
            self.holdPrecond = (on, nowMillis() + 300_000)
            var s = st
            s.preconditioningOn = on
            return s
        }) { p in
            guard let st = self.ui.status else { return .failed("No status yet") }
            let sentAt = nowMillis()
            let car = self.remote.target()
            let r: CommandResult
            if let send = self.sendPreconditioning { r = await send(on, st.programsJson(), p) } else { r = await self.remote.preconditioning(on, st.programsJson(), p, to: car) }
            // Make sure it really stopped; sent once more if the car keeps going.
            var failed = false
            if case .failed = r { failed = true }
            if !on, !failed {
                Task { @MainActor in
                    let stopped = await self.remote.confirmPreconditioningStopped(car, sentAt: sentAt) { @MainActor in (self.ui.status ?? st).programsJson() }
                    if !stopped {
                        self.holdPrecond = nil
                        self.toast(tr("The car still reports pre-heating. Try again, or stop it in the car."))
                    }
                    self.refresh()
                }
            }
            if on, !failed {
                Task { @MainActor in
                    if await self.remote.confirmPreconditioningStarted(car, sentAt: sentAt) == false, self.precondAlreadyOnAt < sentAt {
                        self.holdPrecond = nil
                        self.toast(tr("The car took the command but did not start pre-heating. Some cars won't while unlocked or with a door open."))
                    }
                    self.refresh()
                }
            }
            return r
        }
    }

    /** Saves pre-heating schedules to the car (its 4 program slots), keeping pre-heating on/off as it is. */
    func savePrograms(_ programs: [Program]) {
        let shown: @MainActor (VehicleStatus) -> VehicleStatus = { st in
            var s = st
            s.programs = programs
            return s
        }
        if isDemo {
            Demo.apply("", programs)
            runCommand("Saving schedule", optimistic: shown) { _ in .success }
            return
        }
        runCommand("Saving schedule", optimistic: shown) { p in
            guard let st = self.ui.status else { return .failed("No status yet") }
            let car = self.remote.target()
            let r = await self.remote.preconditioning(st.preconditioningOn, VehicleStatus.programsJsonOf(programs), p, to: car)
            if case .failed = r {} else if self.remote.selected(car) != nil { ChargePower.setPendingPrograms(programs) }
            return r
        }
    }

    /** The schedules as the user set them. */
    func userPrograms(_ st: VehicleStatus?) -> [Program] { st?.programs ?? [] }

    func updateParkedPlace(_ lat: Double?, _ lon: Double?) {
        guard let lat = lat, let lon = lon else {
            if parkedAt != nil { parkedAt = nil }
            return
        }
        func show(_ text: String?) { if parkedAt != text { parkedAt = text } }
        let cfg = ChargeLog.places
        if let h = cfg.home, let hLat = h.lat, let hLon = h.lon, ChargeLog.distanceM(lat, lon, hLat, hLon) <= 50 {
            show("@Home")
            return
        }
        for k in cfg.known {
            if let kLat = k.lat, let kLon = k.lon, ChargeLog.distanceM(lat, lon, kLat, kLon) <= 75 {
                show("@" + (k.name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "Charger" : k.name))
                return
            }
        }
        let key = Fmt.fixed(lat, 4) + "," + Fmt.fixed(lon, 4)   // about 10 m
        if let known = addressCache[key] {
            show(known)
            return
        }
        if key == parkedKey { return }
        parkedKey = key
        show(nil)
        let lookup = services.address
        Task {
            if let a = await lookup(lat, lon) {
                self.addressCache[key] = a
                if self.parkedKey == key { self.parkedAt = a }
            } else if self.parkedKey == key {
                self.parkedKey = ""
            }
        }
    }

    /** True while schedules we sent haven't shown up in the carmaker's status yet. */
    func programsPending() -> Bool { ChargePower.pendingPrograms() != nil }

    /** The car's own limit: daily (stops at the limit set in the car) or trip (charge to 100 %). */
    func setCarChargeLimit(_ daily: Bool) {
        guard let status = ui.status, Caps.battery(status) else { return }
        runCommand(daily ? "Daily charge limit" : "Full charge for a trip", optimistic: { st in
            var s = st
            s.chargeType = daily ? "Partial" : "Full"
            return s
        }) { p in await self.remote.chargeLimit(daily, p) }
    }

    func charging(_ startNow: Bool) {
        guard let status = ui.status, Caps.battery(status) else { return }
        runCommand(startNow ? "Charge now" : "Stop charging", optimistic: { st in
            var s = st
            s.chargingStatus = startNow ? "InProgress" : "Stopped"
            return s
        }) { p in
            let (h, m) = self.startTimeForCar()
            return await self.remote.charging(startNow, h, m, p)
        }
    }

    /// The scheduled start the car gets with a charge command: the next of LionFlow's charging times when they are
    /// on (after a stop the car then starts by itself when the next one opens), else the car's own time.
    private func startTimeForCar() -> (Int, Int) {
        let ws = ChargeTimes.windows(prefs)
        if !ws.isEmpty {
            let next = ChargeTimes.nextStart(ChargeTimes.minutesNow(), ChargeTimes.dayNow(), ws)
            return (next / 60, next % 60)
        }
        return (ui.status?.nextDelayedHour ?? 1, ui.status?.nextDelayedMinute ?? 0)
    }

    /// Turns "only charge between" on or off, or changes its times, and tells the car when to start.
    func setChargeWindow(_ on: Bool, _ from: Int, _ to: Int) {
        guard let st = ui.status, Caps.battery(st) else { return }
        let was = prefs.chargeWindowOn
        update { $0.chargeWindowOn = on; $0.chargeWindowFrom = from; $0.chargeWindowTo = to }
        // Times changed while the option is off: nothing to tell the car (sending would set its scheduled start).
        if !on && !was { return }
        sendChargeWindows()
    }

    /// The days a charging time is used on (`second`: the second one): every day, Monday to Friday or the weekend.
    func setChargeWindowDays(_ second: Bool, _ days: Int) {
        guard let st = ui.status, Caps.battery(st) else { return }
        update { if second { $0.chargeWindow2Days = days } else { $0.chargeWindowDays = days } }
        if prefs.chargeWindowOn { sendChargeWindows() }
    }

    /// Adds, changes or removes the second charging time (used together with the first one).
    func setChargeWindow2(_ on: Bool, _ from: Int, _ to: Int) {
        guard let st = ui.status, Caps.battery(st) else { return }
        update { $0.chargeWindow2On = on; $0.chargeWindow2From = from; $0.chargeWindow2To = to }
        if prefs.chargeWindowOn { sendChargeWindows() }
    }

    /// Sets the car's scheduled start to the next charging time (or back to charging when plugged in, when turned off).
    private func sendChargeWindows() {
        windowTry = nil
        if isDemo || !remote.isSetUp { return }
        let on = prefs.chargeWindowOn
        let (h, m) = on ? startTimeForCar() : (prefs.chargeWindowFrom / 60, prefs.chargeWindowFrom % 60)
        runCommand(on ? "Set charging times" : "Turn off charging times", optimistic: { s in
            var s = s
            if on { s.nextDelayedHour = h; s.nextDelayedMinute = m }
            return s
        }) { p in await self.remote.charging(!on, h, m, p) }
    }

    /// LionFlow's charging times, each time the car is read (app open, or a read in the background): stops charging
    /// outside them (the car then waits for the next one), and starts it when the car is plugged in during one but
    /// waits. At most 3 tries 5 minutes apart for the same thing. The notification at the end of each charging time
    /// (ChargeWindowAlert) covers the times the iPhone doesn't let LionFlow read the car.
    private func chargeWindowIfNeeded(_ st: VehicleStatus) {
        let held = heldAtLimit(st)   // first, so it is also cleared on unplugging when the times are off
        let ws = ChargeTimes.windows(prefs)
        guard !ws.isEmpty, !isDemo, remote.isSetUp, ui.commandInProgress == nil, Caps.battery(st), st.energyType != "Fuel" else { return }
        let inside = ChargeTimes.inside(ChargeTimes.minutesNow(), ChargeTimes.dayNow(), ws)
        let pct = st.batteryPct ?? 0
        let overLimit = prefs.chargeLimitOn && (pct >= Double(prefs.chargeLimitPct - 1) || held)
        let what: String
        if st.isCharging && !inside { what = "stop" }
        else if inside && st.plugged && !st.isCharging && st.chargingStatus != "Finished" && !overLimit && pct < 99 { what = "start" }
        else { windowTry = nil; return }
        let now = nowMillis()
        let tries = windowTry?.what == what ? windowTry!.tries : 0
        if tries >= 3 || (windowTry?.what == what && now - windowTry!.at < 5 * 60_000) { return }
        windowTry = (what, now, tries + 1)
        let (h, m) = startTimeForCar()
        remote.addLog("charging times: \(what) (try \(tries + 1)), the car starts at \(TimeFmt.hm(h, m))")
        runCommand(what == "stop" ? "Stop charging" : "Charge now", optimistic: { s in
            var s = s
            s.chargingStatus = what == "stop" ? "Stopped" : "InProgress"
            return s
        }) { p in await self.remote.charging(what == "start", h, m, p) }
    }

    /// Called when the charge-limit notification's "Stop charging" stops the car: remembers "<limit %>,<% when stopped>".
    func markStoppedAtLimit(_ st: VehicleStatus) {
        guard prefs.chargeLimitOn, let pct = st.batteryPct else { return }
        settings.setRaw("chargeLimitHeld", "\(prefs.chargeLimitPct),\(pct)")
    }

    /// True while the car is still plugged in after it was stopped at the charge limit, and the level hasn't dropped
    /// since. The stop can come a little before the limit, so without this the charging times saw "plugged in, waiting,
    /// below the limit" and started it again: charge, stop, charge. Cleared when unplugged or the limit changes.
    func heldAtLimit(_ st: VehicleStatus) -> Bool {
        let p = settings.raw("chargeLimitHeld").split(separator: ",").map(String.init)
        guard p.count == 2, let limit = Int(p[0]), let stoppedAt = Double(p[1]) else { return false }
        if !st.plugged || !prefs.chargeLimitOn || limit != prefs.chargeLimitPct {
            settings.setRaw("chargeLimitHeld", "")
            return false
        }
        guard let pct = st.batteryPct else { return true }
        return pct > stoppedAt - 3
    }

    /// "Always charge right away": when the car is plugged in and waits for its own scheduled start (the car can
    /// turn it back on by itself), charging is started. Once each time it is plugged in; see ChargePower.rightAwayDue.
    /// On the iPhone this happens while the app is open.
    private func chargeRightAwayIfWaiting(_ st: VehicleStatus) {
        guard prefs.chargeRightAway, !prefs.chargeWindowOn, !isDemo, remote.isSetUp, ui.commandInProgress == nil, Caps.battery(st),
              st.energyType != "Fuel", ChargePower.rightAwayDue(st, limitPct: nil) else { return }
        ChargePower.rightAwayTried()
        toast("Charging started: the car was waiting for its scheduled start.")
        runCommand("Charge now", optimistic: { s in
            var s = s
            s.chargingStatus = "InProgress"
            return s
        }) { p in
            await self.remote.charging(true, st.nextDelayedHour ?? 23, st.nextDelayedMinute ?? 0, p)
        }
    }

    /// Sets the car's scheduled (delayed) start, like the timer button in the car: it charges from that time.
    func setScheduledStart(_ hour: Int, _ minute: Int) {
        runCommand("Set scheduled start", optimistic: { s in
            var s = s
            s.nextDelayedHour = hour
            s.nextDelayedMinute = minute
            return s
        }) { p in
            await self.remote.charging(false, hour, minute, p)
        }
    }

    /// Turns off the car's scheduled (delayed) start, so it charges as soon as it is plugged in. "Stop charging"
    /// works by setting that scheduled start, so it can stay on afterwards.
    func clearScheduledStart() {
        runCommand("Turn off scheduled start") { p in
            let st = self.ui.status
            return await self.remote.charging(true, st?.nextDelayedHour ?? 1, st?.nextDelayedMinute ?? 0, p)
        }
    }

    func wakeUp() { runCommand("Wake car") { p in await self.remote.wakeUp(p) } }

    // MARK: Location, weather, chargers

    func loadLocationAndWeather() {
        let loc = services.lastKnownLocation()
        let st = ui.status
        guard let lat = loc?.lat ?? st?.lat, let lon = loc?.lon ?? st?.lon else { return }
        ui.myLat = loc?.lat
        ui.myLon = loc?.lon
        let forecast = services.weather
        Task {
            if let w = try? await forecast(lat, lon) { self.ui.weather = w }
        }
        loadChargers(lat, lon)
    }

    private var chargerCache: URL { services.cacheDir.appendingPathComponent("chargers.json") }

    /** Saved chargers for this area (within about 3 km), so the map fills at once and survives busy servers. */
    private func cachedChargers(_ src: String, _ lat: Double, _ lon: Double, _ maxAgeMs: Int64) -> [Charger]? {
        guard let text = try? String(contentsOf: chargerCache, encoding: .utf8), let j = try? JSONObject(text) else { return nil }
        guard let jLat = j.num("lat"), let jLon = j.num("lon"), j.has("time"), let items = j.optJSONArray("items") else { return nil }
        let near = abs(jLat - lat) < 0.03 && abs(jLon - lon) < 0.05
        if j.optString("src") == src && near && nowMillis() - j.optLong("time") < maxAgeMs {
            return items.objects().map { Charger.fromJson($0) }
        }
        return nil
    }

    private func saveChargers(_ src: String, _ lat: Double, _ lon: Double, _ list: [Charger]) {
        let items = JSONArray()
        for c in list { items.put(c.toJson()) }
        let j = JSONObject()
        j.put("src", src)
        j.put("lat", lat)
        j.put("lon", lon)
        j.put("time", nowMillis())
        j.put("items", items)
        try? j.toString().write(to: chargerCache, atomically: true, encoding: .utf8)
    }

    private var chargerRetries = 0
    private var viewTask: Task<Void, Never>?
    /** The last part of the map whose chargers were loaded (south, west, north, east). */
    private var lastBox: [Double]?

    /// Chargers in the part of the map on show, added to those already known, so moving the map to another town
    /// shows its chargers too, not only those near the car. Called when the map stops moving. Same as the Android app.
    func loadChargersInView(_ south: Double, _ west: Double, _ north: Double, _ east: Double) {
        if settings.value.chargerSource != "osm" { return }
        if let b = lastBox, south >= b[0], west >= b[1], north <= b[2], east <= b[3] { return }
        viewTask?.cancel()
        let inBox = services.chargersInBox
        viewTask = Task {
            try? await Task.sleep(nanoseconds: 700_000_000)   // the map may still be moving
            if Task.isCancelled { return }
            let dLat = (north - south) * 0.2
            let dLon = (east - west) * 0.2
            let box = [south - dLat, west - dLon, north + dLat, east + dLon]
            do {
                let list = try await inBox(box[0], box[1], box[2], box[3])
                if Task.isCancelled { return }
                self.lastBox = box
                var seen = Set<String>()
                self.ui.chargers = Array((list + self.ui.chargers).filter { seen.insert($0.id).inserted }.prefix(2000))
                self.ui.chargerError = nil
            } catch {
                if Task.isCancelled || error is CancellationError { return }
                self.remote.addLog("chargers in view failed: \(Http.describe(error))")
                self.ui.chargerError = error is BusyException ? "Charger servers are busy — try again in a minute" : "Couldn't load chargers"
            }
        }
    }

    func loadChargers(_ lat: Double? = nil, _ lon: Double? = nil) {
        let src = settings.value.chargerSource
        if src == "nobil" {
            ui.chargerError = "NOBIL isn't available in this build — switch to OpenStreetMap"
            return
        }
        guard let la = lat ?? ui.myLat ?? ui.status?.lat, let lo = lon ?? ui.myLon ?? ui.status?.lon else { return }
        // Fresh enough (6 h): no network at all.
        if let list = cachedChargers(src, la, lo, 6 * 3_600_000) {
            ui.chargers = list
            ui.chargerError = nil
            return
        }
        // Show older saved chargers right away while fetching.
        if let list = cachedChargers(src, la, lo, 30 * 86_400_000) { ui.chargers = list }
        let near = services.chargersNear
        Task {
            do {
                let list = try await near(la, lo)
                if !list.isEmpty { self.saveChargers(src, la, lo, list) }
                self.chargerRetries = 0
                self.lastBox = nil   // the list below replaces the chargers of the map: the view must be loaded again
                self.ui.chargers = list
                self.ui.chargerError = list.isEmpty ? "No chargers found nearby" : nil
            } catch {
                let haveOld = !self.ui.chargers.isEmpty
                let short: String
                if error is BusyException { short = "Charger servers are busy" } else if error is URLError { short = "No connection" } else { short = "Couldn't load chargers" }
                self.remote.addLog("chargers failed: \(Http.describe(error))")
                self.ui.chargerError = haveOld ? "\(short) — showing saved chargers" : "\(short) — try again in a minute"
                // The free servers are often busy for a minute or two: try again by itself, twice.
                if !haveOld && self.chargerRetries < 2 {
                    self.chargerRetries += 1
                    let wait: UInt64 = self.chargerRetries == 1 ? 30 : 90
                    Task { @MainActor in
                        try? await Task.sleep(nanoseconds: wait * 1_000_000_000)
                        if self.ui.chargers.isEmpty { self.loadChargers(la, lo) }
                    }
                }
            }
        }
    }

    // MARK: Trips

    /** Hourly outside temperatures for the Reports tab (epoch hour → °C), and how the lookup stands: "" | loading | nopos | failed. */
    @Published private(set) var reportTemps: [Int64: Double] = [:]
    @Published private(set) var reportTempsState = ""
    private var reportTempsFrom = Int64.max

    /** Gets the temperatures back to `fromMs` for where the car is (else home, else this phone). Once per stretch of time. */
    func loadReportTemps(_ fromMs: Int64) {
        if reportTempsState == "loading" { return }
        if !reportTemps.isEmpty && fromMs >= reportTempsFrom - 86_400_000 { return }
        let home = ChargeLog.places.home
        guard let lat = ui.status?.lat ?? home?.lat ?? ui.myLat, let lon = ui.status?.lon ?? home?.lon ?? ui.myLon else {
            reportTempsState = "nopos"
            return
        }
        reportTempsState = "loading"
        Task {
            do {
                self.reportTemps = try await TempHistory.load(lat, lon, fromMs)
                self.reportTempsFrom = fromMs
                self.reportTempsState = ""
            } catch {
                self.remote.addLog("reports: no temperature history · \(Http.describe(error))")
                self.reportTempsState = "failed"
            }
        }
    }

    private var tripsLoad = 0 // the newest load; an older one shows nothing

    /// A load that a newer one replaced, or whose car is no longer selected: it shows nothing.
    private func isOldLoad(_ load: Int, _ vin: String) -> Bool { load != tripsLoad || ui.vehicle?.vin != vin }

    /// However the newest load ends, nothing is loading any more.
    private func endTripLoad(_ load: Int) { if load == tripsLoad { ui.tripsLoading = false } }

    func loadTrips(_ daysAsked: Int = 30) {
        let days = min(max(daysAsked, tripsDays), 1100)
        tripsDays = days
        if isDemo {
            ui.trips = Demo.trips()
            ui.tripsLoading = false
            return
        }
        guard let v = ui.vehicle else { return }
        ui.tripsLoading = true
        tripsLoad += 1
        let load = tripsLoad
        Task {
            defer { self.endTripLoad(load) }
            do {
                let res = try await self.api.allTrips(v, nowMillis() - Int64(days) * 86_400_000)
                let vehicle = self.ui.vehicle.flatMap { $0.vin == v.vin ? $0 : nil } ?? v
                // With "Keep trip history" on, trips saved earlier are added to what the server still has.
                let raw = self.prefs.keepTrips ? TripHistory.merge(self.services.filesDir, v.vin, res.trips) : res.trips
                if self.isOldLoad(load, v.vin) { return }
                if raw.count > res.trips.count { self.remote.addLog("trips: \(raw.count - res.trips.count) more from the history saved on this phone") }
                let parsed = self.api.parseTrips(vehicle, raw, fuelUnitMl: self.prefs.fuelUnitMl)
                let fuel = AppModel.fuelFigures(raw)
                if !fuel.isEmpty { self.remote.addLog("trips: fuel figures from the car, newest first: " + fuel) }
                let battery = self.ui.status.flatMap { $0.energyType == "Fuel" ? nil : ChargePower.usableKwh($0) }
                let scale = ChargePower.tripEnergyScale(self.ui.status)
                if scale != 1.0 { self.remote.addLog("trips: the car's energy figures scaled by \(String(format: "%.2f", scale)) to the battery size in Settings") }
                let all = TripEnergy.fill(parsed, batteryKwh: battery, logged: CarTrips.list(), carScale: scale)
                let fromCar = parsed.filter { ($0.kwh ?? 0) > 0 }.count
                let worked = all.filter { $0.energyEstimated }.count
                if !parsed.isEmpty { self.remote.addLog("trips: energy from the car \(fromCar), worked out \(worked), missing \(all.count - fromCar - worked)") }
                self.tripsNone = res.noneFound
                if res.noneFound { self.remote.addLog("trips: the server says no trips were found") }
                let newest = all.map { $0.startMillis ?? 0 }.max() ?? 0
                if newest > 0 { self.remote.addLog("trips: newest from Peugeot " + AppModel.stamp(newest)) }
                self.remote.addLog("trips: \(all.count) from the last \(days) days")
                let merged = AppModel.newestFirst(self.withCarTrips(self.oneCopyPerDrive(all + self.loadImportedTrips(), v.vin)))
                self.ui.trips = merged
                self.ui.tripsLoading = false
                if let st = self.ui.status { self.ui.status = self.withTripFuel(st, merged) }
                self.autoTagNow()
            } catch {
                if self.isOldLoad(load, v.vin) { return }
                self.ui.tripsLoading = false
                // Offline or a server error: the history saved on this phone (if kept) still shows.
                let saved = self.prefs.keepTrips ? self.api.parseTrips(v, TripHistory.merge(self.services.filesDir, v.vin, []), fuelUnitMl: self.prefs.fuelUnitMl) : []
                self.ui.trips = AppModel.newestFirst(self.withCarTrips(self.oneCopyPerDrive(saved + self.loadImportedTrips(), v.vin)))
                self.toast("Couldn't load trips — \(Http.describe(error))")
            }
        }
    }

    private func oneCopyPerDrive(_ list: [Trip], _ vin: String?) -> [Trip] {
        TripImport.oneCopyPerDrive(list, vin ?? "", TripEdits(settings.tripEditsJson), tags.data)
    }

    private static func newestFirst(_ list: [Trip]) -> [Trip] {
        stableSorted(list, by: { ($0.startMillis ?? 0) > ($1.startMillis ?? 0) })
    }

    /** The trips as a file anyone can open in a spreadsheet. */
    func exportTripsCsv() throws -> URL {
        let dir = services.cacheDir.appendingPathComponent("exports", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let file = dir.appendingPathComponent("lionflow-trips.csv")
        var sb = "id,start,end,distance_km,duration_min,energy_kwh,avg_kwh_per_100km,avg_speed_kmh,tag\n"
        for t in ui.trips {
            let name = tags.tagOf(t.id)?.name ?? ""
            let cells: [String] = [
                t.id,
                t.startMillis.map { AppModel.stamp($0) } ?? "",
                t.endMillis.map { AppModel.stamp($0) } ?? "",
                Fmt.fixed(t.distanceKm, 1),
                t.durationSec.map { Fmt.fixed($0 / 60, 0) } ?? "",
                t.kwh.map { Fmt.fixed($0, 2) } ?? "",
                t.avgKwhPer100.map { Fmt.fixed($0, 1) } ?? "",
                t.avgSpeedKmh.map { Fmt.fixed($0, 0) } ?? "",
                AppModel.oneCell(name),
            ]
            sb += cells.joined(separator: ",") + "\n"
        }
        try sb.write(to: file, atomically: true, encoding: .utf8)
        return file
    }

    /** A name as one cell of a CSV line: commas, quotes and line breaks become spaces. */
    static func oneCell(_ text: String) -> String {
        var out = String.UnicodeScalarView()
        for u in text.unicodeScalars { out.append((u == "," || u == "\r" || u == "\n" || u == "\"") ? " " : u) }
        return String(out)
    }

    /** Imports trips from a CSV or .myp file (LionFlow's own, or the official app's export). */
    @discardableResult
    func importTripsCsv(_ read: @escaping @Sendable () -> String?) -> Task<Void, Never> {
        toast("Loading…")
        return Task {
            // Reading and parsing a large file takes seconds: off the main actor. The stored list is changed back on it,
            // in one step, so two imports can't lose each other's rows.
            let parsed = await Task.detached(priority: .userInitiated) { () -> (rows: [TripImport.Row], notDriven: Int, noTrips: Bool)? in
                guard let text = read() else { return nil }
                // The official app's export also lists "trips" where the car was started but not driven: left out.
                let all = (try? TripImport.parse(text)) ?? []
                let rows = all.filter { r in
                    let id = r.json.optString("id")
                    return !((id.hasPrefix("myp-") || id.hasPrefix("csv-")) && r.json.optDouble("km", 0) < 0.05)
                }
                // Distinct ids, as for "already there": the numbers add up to the trips in the file.
                func ids(_ l: [TripImport.Row]) -> Int { Set(l.map { $0.json.optString("id") }).count }
                return (rows, ids(all) - ids(rows), all.isEmpty && TripImport.holdsNoTrips(text))
            }.value
            guard let parsed else { toast("Couldn't read that file"); return }
            storeImport(parsed.rows, notDriven: parsed.notDriven, noTrips: parsed.noTrips)
        }
    }

    private func storeImport(_ rows: [TripImport.Row], notDriven: Int, noTrips: Bool) {
        if rows.isEmpty && notDriven == 0 {
            if noTrips { toast(tr("That file holds no trips: the official app exported an empty list.")); return }
            toast(tr("Couldn't read any trips from that file. Send it to me on GitHub and I'll add support for it."))
            return
        }
        let arr = (try? JSONArray(settings.importedTripsJson)) ?? JSONArray()
        var have = Dictionary(arr.objects().map { ($0.optString("id"), $0) }, uniquingKeysWith: { _, last in last })
        var count = 0
        var tagged: [String: String] = [:]
        for r in rows {
            let id = r.json.optString("id")
            // A trip already stored keeps its values; only missing litres are added.
            if let stored = have[id] { TripImport.fillFuel(stored, r.json); continue }
            have[id] = r.json
            arr.put(r.json)
            count += 1
            if let tag = r.tag { tagged[id] = tag }
        }
        settings.importedTripsJson = arr.toString()
        if !tagged.isEmpty {
            tags.setByName(loadImportedTrips().compactMap { t in tagged[t.id].map { (t, $0) } })
        }
        let already = Set(rows.map { $0.json.optString("id") }).count - count
        if count == 0 {
            toast("No new trips. Already there: \(already). Left out, car not driven: \(notDriven).")
        } else if already == 0 && notDriven == 0 {
            toast("Imported \(count) trips")
        } else {
            toast("Imported trips: \(count). Already there: \(already). Left out, car not driven: \(notDriven).")
        }
        // The .myp trips are read again from storage, so that litres just filled in show.
        let others = ui.trips.filter { !$0.id.hasPrefix("myp-") }
        ui.trips = AppModel.newestFirst(TripEdits(settings.tripEditsJson).apply(oneCopyPerDrive(others + loadImportedTrips(), ui.vehicle?.vin)))
    }

    /// Deletes a trip from the history. Trips from Peugeot's server stay hidden, also when the server sends them again.
    func deleteTrip(_ t: Trip) {
        var e = TripEdits(settings.tripEditsJson)
        if !e.deleted.contains(t.id) { e.deleted.append(t.id) }
        e.edits[t.id] = nil
        settings.tripEditsJson = e.toJson()
        // An imported trip is removed from the imports too.
        if let arr = try? JSONArray(settings.importedTripsJson) {
            let kept = JSONArray()
            for o in arr.objects() where o.optString("id") != t.id { kept.put(o) }
            if kept.length() != arr.length() { settings.importedTripsJson = kept.toString() }
        }
        remote.addLog("trips: deleted a trip by hand")
        ui.trips = ui.trips.filter { $0.id != t.id }
    }

    /// Corrects a trip's times, distance or energy by hand; kept over what the server sends.
    func editTrip(_ t: Trip, _ edit: TripEdits.Edit) {
        var e = TripEdits(settings.tripEditsJson)
        let before = e.edits[t.id]
        e.edits[t.id] = TripEdits.Edit(start: edit.start ?? before?.start, end: edit.end ?? before?.end,
                                       km: edit.km ?? before?.km, kwh: edit.kwh ?? before?.kwh)
        settings.tripEditsJson = e.toJson()
        ui.trips = AppModel.newestFirst(ui.trips.map { $0.id == t.id ? TripEdits.apply($0, edit) : $0 })
    }

    /** Adds the trips LionFlow logged from the car's own reports, where the carmaker's list or an import has none at that time. */
    private func withCarTrips(_ list: [Trip]) -> [Trip] {
        TripEdits(settings.tripEditsJson).apply(withCarTripsOnly(list))
    }

    private func withCarTripsOnly(_ list: [Trip]) -> [Trip] {
        let own = CarTrips.list()
        if own.isEmpty { return list }
        let slack: Int64 = 20 * 60_000
        let extra = own.filter { o in
            guard let a = o.startMillis else { return false }
            let b = o.endMillis ?? a
            return !list.contains { t in
                guard let ta = t.startMillis else { return false }
                let tb = t.endMillis ?? ta
                return ta <= b + slack && tb >= a - slack
            }
        }
        return list + extra
    }

    private func loadImportedTrips() -> [Trip] {
        guard let a = try? JSONArray(settings.importedTripsJson) else { return [] }
        return a.objects().map { CarTrips.importedTrip($0) }
    }

    // MARK: Backup

    /** Everything kept on this phone in one file, without the sign-in (see Backup). */
    func exportBackup() throws -> URL {
        if isDemo { throw AppError("Couldn't make the backup") }
        if let v = ui.vehicle { settings.setNameFor(v.vin, settings.value.carName) }
        let dir = services.cacheDir.appendingPathComponent("exports", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let file = dir.appendingPathComponent(Backup.fileName)
        try Backup.export(settings.defaults, filesDir: services.filesDir, cars: signedInCars()).write(to: file, atomically: true, encoding: .utf8)
        return file
    }

    /** The cars of every account signed in on this phone. */
    private func signedInCars() -> [String] {
        var seen = Set<String>()
        return settings.accounts().filter { api.isSignedInTo($0.id) }.flatMap { api.cachedVehiclesOf($0.id) }.map { $0.vin }
            .filter { seen.insert($0).inserted }
    }

    /** True when the backup was made with other cars than the ones signed in here (false when there is nothing to compare). */
    func backupFromOtherAccount(_ c: Backup.Contents) -> Bool {
        let here = Set(signedInCars())
        return !here.isEmpty && !c.cars.isEmpty && here.isDisjoint(with: c.cars)
    }

    /// Puts a checked backup back (see Backup.read), then reads everything again as at a start, so nothing in memory
    /// writes the old values back. The sign-in on this phone stays as it is.
    func restoreBackup(_ c: Backup.Contents) {
        if isDemo { return }
        stopTicker()
        let signedIn = settings.accounts().contains { api.isSignedInTo($0.id) }
        Backup.write(c, settings.defaults, filesDir: services.filesDir, keepAccounts: signedIn)
        settings.reload()
        let s = settings.value
        L10n.setPreference(s.language)
        TimeFmt.setPreference(s.timeFormat)
        prefs = s
        if !signedIn && settings.activeAccount != api.profile { api.switchProfile(settings.activeAccount) }
        tags.reload(settings.tripTagsJson)
        ChargeLog.reload()
        GarageDoor.all.forEach { $0.reload() }
        services.statusChanged(nil)
        let wasReady = ui.phase == .ready
        var fresh = UiState()
        fresh.tab = ui.tab
        fresh.photoPath = curPhoto()
        fresh.serviceHistory = loadHistory()
        ui = fresh
        if wasReady && api.isSignedIn {
            // Already unlocked: no need to ask for the security code again.
            ui.vehicle = api.cachedVehicle()
            ui.vehicles = api.cachedVehicles()
            ui.phase = .ready
            onUnlocked()
        } else {
            decideStartPhase()
        }
        dataVersion += 1
        toast("Backup restored")
    }

    // MARK: Service history and photo

    private func loadHistory() -> [ServiceEntry] {
        guard let a = try? JSONArray(services.settings.serviceHistoryJson) else { return [] }
        let list = a.objects().map { ServiceEntry(title: $0.optString("title"), note: $0.optString("note"), dateMillis: $0.optLong("date")) }
        return stableSorted(list, by: { $0.dateMillis > $1.dateMillis })
    }

    private func saveHistory(_ list: [ServiceEntry]) {
        let a = JSONArray()
        for e in list {
            let j = JSONObject()
            j.put("title", e.title)
            j.put("note", e.note)
            j.put("date", e.dateMillis)
            a.put(j)
        }
        settings.serviceHistoryJson = a.toString()
        ui.serviceHistory = loadHistory()
    }

    func addServiceEntry(_ title: String, _ note: String, dateMillis: Int64? = nil) {
        saveHistory(loadHistory() + [ServiceEntry(title: title, note: note, dateMillis: dateMillis ?? nowMillis())])
    }

    /** Changes an entry the user logged: what was done, the note and the date. */
    func updateServiceEntry(_ old: ServiceEntry, _ new: ServiceEntry) {
        var list = loadHistory()
        guard let i = list.firstIndex(of: old) else { return }
        list[i] = new
        saveHistory(list)
    }

    func deleteServiceEntry(_ e: ServiceEntry) {
        saveHistory(loadHistory().filter { $0 != e })
    }

    /** Keeps a photo of the car (JPEG data) on this phone. */
    func savePhoto(_ jpeg: Data) {
        // Demo mode gets its own throw-away photo; the real one is never touched or shown.
        let vin = ui.vehicle?.vin
        let name = isDemo ? "demo_photo.jpg" : "car_photo_\(vin ?? "x").jpg"
        let file = (isDemo ? services.cacheDir : services.filesDir).appendingPathComponent(name)
        do {
            try jpeg.write(to: file, options: .atomic)
            if !isDemo, let vin = vin { settings.setPhotoFor(vin, name) }
            ui.photoPath = file.path + "?" + String(nowMillis())
        } catch {
            toast("Couldn't save the photo")
        }
    }
}

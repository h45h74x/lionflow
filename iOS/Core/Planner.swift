import Foundation
import Combine

/// The trip planner's state and actions: a port of the Android app's plan/Planner.kt. Lives in the app model, so a
/// plan survives switching tabs.
@MainActor
final class Planner: ObservableObject {
    private let settings: SettingsStore
    private let status: () -> VehicleStatus?
    private let trips: () -> [Trip]
    private let myPos: () -> (Double, Double)?
    private let prices: Prices

    @Published var open = false
    /** The address form is showing (phones: full screen). */
    @Published var editing = true
    /** nil = where the car is. */
    @Published var from: Place? = nil
    @Published var to: Place? = nil
    /** Up to 3 places the trip passes through, in order; nil = a slot the user is still filling in. */
    @Published var vias: [Place?] = []
    /** Minutes to stay at each via stop (same order as `vias`). */
    @Published var stays: [Int] = []
    /** nil = the car's current charge. */
    @Published var startPct: Int? = nil
    @Published var minPct: Int
    @Published var targetPct: Int

    @Published private(set) var route: RouteData? = nil
    @Published private(set) var chargers: [PlanCharger] = []
    @Published private(set) var plan: Plan? = nil
    @Published private(set) var busy: String? = nil
    @Published private(set) var error: String? = nil
    @Published private(set) var model = Consumption.Model(factor: 1.0, trips: 0)
    @Published private(set) var edits: [StopEdit] = []
    @Published private(set) var excluded: Set<String> = []
    /** The start and end the current plan was made for. */
    @Published private(set) var planFrom: Place? = nil
    @Published private(set) var planTo: Place? = nil
    /** Round trip: drive to the destination, stay `destStay` minutes, then back to the start. */
    @Published private(set) var roundTrip = false
    @Published private(set) var destStay = 30
    /** True when the plan showing is a round trip (the destination is then the last of `planVias`). */
    @Published private(set) var planRound = false
    @Published private(set) var planVias: [Place] = []
    @Published private(set) var planStays: [Int] = []

    /** When the trip starts; nil = now. A time that has passed counts as now. */
    @Published private(set) var departAt: Int64? = nil
    /** The departure time of a saved trip that is being shown as it was planned. */
    private var savedDepart: Int64? = nil
    func departMillis() -> Int64 {
        if let s = savedDepart { return s }
        if let d = departAt, d > nowMillis() { return d }
        return nowMillis()
    }

    /** A car ferry on the route with the wait for it: when it leaves (if the timetable is known) and minutes to wait. */
    struct FerryInfo { let ferry: Ferry; let waitMin: Int; let departMs: Int64? }
    @Published private(set) var ferryInfo: [FerryInfo] = []

    /** One of the routes found: the road, and its plan once that is worked out (nil until then). */
    struct AltRoute { let route: RouteData; let plan: Plan?; let raw: [RawCharger]?; var full = true }
    @Published private(set) var alts: [AltRoute] = []
    @Published private(set) var altIndex = 0
    /** True once the user has chosen a route themselves: then the planner no longer switches on its own. */
    private var userPicked = false
    /** Set when the planner switched to the route with the fewest charging stops. */
    @Published private(set) var autoPicked = false
    private var altJob: Task<Void, Never>? = nil

    @Published private(set) var saved: [Place] = []
    @Published private(set) var recent: [Place] = []
    @Published private(set) var results: [Place] = []
    @Published private(set) var searching = false
    /** Trips saved from the planner. */
    @Published private(set) var savedTrips: [SavedTrip] = SavedTrips.all()

    private var searchJob: Task<Void, Never>? = nil
    private var planJob: Task<Void, Never>? = nil
    private var corridorFor: RouteData? = nil
    private var corridorRaw: [RawCharger] = []
    private var viaRawKey = ""
    private var viaRaw: [RawCharger] = []
    /** The car's top charging power used for the plan, and how many of its own fast charges that was fitted to (0 = a typical figure). */
    @Published private(set) var carKw = 0.0
    @Published private(set) var fitCount = 0
    /** The car's top charging speed in kW as set by the user; 0 = worked out from its fast charges (or a typical figure). */
    @Published private(set) var userKw = 0
    /** The charger lookup, started as soon as a long route is known so it runs while the first plan is worked out. */
    private var prefetch: Task<[RawCharger], Error>? = nil
    private var prefetchFor: RouteData? = nil
    private var prefetchFull = true
    /** True when the chargers loaded for this route cover all of it, false when only the stretches where a stop could be needed. */
    private var corridorFull = true
    private var condJob: Task<Void, Never>? = nil
    private var condFor: RouteData? = nil
    private var priceCountry = ""
    var pricesAsOf: String { prices.asOf }

    init(settings: SettingsStore, pricesJson: String, status: @escaping () -> VehicleStatus?, trips: @escaping () -> [Trip], myPos: @escaping () -> (Double, Double)?) {
        self.settings = settings
        self.status = status
        self.trips = trips
        self.myPos = myPos
        prices = Prices(pricesJson)
        minPct = min(max(Int(settings.raw("planMin")) ?? 20, 5), 50)
        targetPct = min(max(Int(settings.raw("planTarget")) ?? 80, 50), 100)
        if let kw = Int(settings.raw("planKw")), kw >= 20, kw <= 350 { userKw = kw }
        saved = loadPlaces("planSaved")
        recent = loadPlaces("planRecent")
    }

    func carPct() -> Int { status()?.batteryPct.map { min(max($0.roundToInt, 1), 100) } ?? 80 }
    func startNow() -> Int { startPct ?? carPct() }
    func batteryKwh() -> Double { status().map { ChargePower.usableKwh($0) } ?? 73.0 }

    private static func cancelled(_ e: Error) -> Bool { e is CancellationError || (e as? URLError)?.code == .cancelled }

    // ---------------- addresses ----------------

    /** Suggestions while typing; waits for a short pause first. */
    func search(_ q: String) {
        searchJob?.cancel()
        let text = q.trimmingCharacters(in: .whitespacesAndNewlines)
        if text.count < 2 { results = []; searching = false; return }
        searchJob = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 350_000_000)
            guard let self = self, !Task.isCancelled else { return }
            self.searching = true
            var near = self.myPos()
            if near == nil, let st = self.status(), let la = st.lat, let lo = st.lon { near = (la, lo) }
            do {
                let found = try await PlanApi.search(text, near?.0, near?.1, L10n.lang)
                if Task.isCancelled { return }
                self.results = found
            } catch {
                if Planner.cancelled(error) || Task.isCancelled { return }
                self.results = []
            }
            self.searching = false
        }
    }

    func clearSearch() { searchJob?.cancel(); results = []; searching = false }

    private func same(_ a: Place, _ b: Place) -> Bool { a.name == b.name && Geo.km(a.lat, a.lon, b.lat, b.lon) < 0.05 }
    func isSaved(_ p: Place) -> Bool { saved.contains { same($0, p) } }
    func toggleSaved(_ p: Place) {
        saved = isSaved(p) ? saved.filter { !same($0, p) } : Array(([p] + saved).prefix(20))
        storePlaces("planSaved", saved)
    }

    /** Takes a place off the list of recent destinations. */
    func removeRecent(_ p: Place) {
        recent = recent.filter { !same($0, p) }
        storePlaces("planRecent", recent)
    }

    private func remember(_ p: Place) {
        recent = Array(([p] + recent.filter { !same($0, p) }).prefix(6))
        storePlaces("planRecent", recent)
    }

    private func loadPlaces(_ key: String) -> [Place] {
        let text = settings.raw(key)
        guard let a = try? JSONArray(text.isEmpty ? "[]" : text) else { return [] }
        return a.objects().filter { $0.has("la") && $0.has("lo") }.map { PlanStore.place($0) }
    }

    private func storePlaces(_ key: String, _ list: [Place]) {
        let a = JSONArray()
        for p in list { a.put(PlanStore.place(p)) }
        settings.setRaw(key, a.toString())
    }

    // ---------------- planning ----------------

    /** Where the trip starts: the chosen address, else the car, else the phone. */
    private func origin() -> Place? {
        if let f = from { return f }
        let country = settings.value.country
        if let st = status(), let la = st.lat, let lo = st.lon { return Place(name: "Car's position", detail: "", lat: la, lon: lo, country: country) }
        return myPos().map { Place(name: "My position", detail: "", lat: $0.0, lon: $0.1, country: country) }
    }

    /** Finds the route and plans the stops. */
    func go() {
        guard let b = to else { return }
        planJob?.cancel()
        savedDepart = nil
        planJob = Task { [weak self] in
            guard let self = self else { return }
            self.error = nil
            guard let a = self.origin() else { self.error = "Choose where the trip starts"; return }
            do {
                self.busy = "Finding the route…"
                let shown = Array(self.vias.indices.filter { self.vias[$0] != nil }.prefix(3))
                let via = shown.compactMap { self.vias[$0] }
                let stay = shown.map { $0 < self.stays.count ? self.stays[$0] : 0 }
                let round = self.roundTrip && Geo.km(a.lat, a.lon, b.lat, b.lon) > 0.3
                // A round trip with no stops on the way is the one-way route there and the same road back: half the work.
                let rs: [RouteData]
                if round && via.isEmpty { rs = try await PlanApi.routes(a, b, []).map { $0.roundTrip() } }
                else if round { rs = try await PlanApi.routes(a, a, via + [b]) }
                else { rs = try await PlanApi.routes(a, b, via) }
                try Task.checkCancellation()
                let r = rs[0]
                self.altJob?.cancel()
                self.alts = rs.map { AltRoute(route: $0, plan: nil, raw: nil) }
                self.altIndex = 0; self.ferryInfo = []; self.userPicked = false; self.autoPicked = false
                self.edits = []; self.excluded = []; self.chargers = []; self.corridorFor = nil; self.corridorRaw = []; self.viaRawKey = ""; self.viaRaw = []
                self.route = r; self.planFrom = a; self.planRound = round
                if round { self.planTo = a; self.planVias = via + [b]; self.planStays = stay + [self.destStay] } else { self.planTo = b; self.planVias = via; self.planStays = stay }
                self.prefetch?.cancel(); self.prefetch = nil; self.prefetchFor = nil; self.condJob?.cancel()
                if r.totalKm > 120 {
                    let (o0, m0) = self.context()
                    let zones = self.needZones(r, o0, m0)
                    self.prefetchFor = r; self.prefetchFull = zones == nil
                    self.prefetch = Task.detached { try await PlanApi.chargers(r, zones) }
                }
                // Hills and weather are fetched at the same time as the chargers, not one after the other.
                self.condFor = r
                self.condJob = Task { [weak self] in await self?.ensureConditions(r) }
                self.priceCountry = !a.country.isEmpty && a.country.lowercased() == b.country.lowercased() ? a.country : ""
                self.remember(b)
                if let f = self.from { self.remember(f) }
                for v in via { self.remember(v) }
                try await self.compute()
                self.editing = false
                // The forecast sometimes fails on the first try: ask once more in the background and redo the plan.
                if self.missingWeather(r) {
                    try await Task.sleep(nanoseconds: 1_500_000_000)
                    try await self.compute()
                }
                self.startAlts()
            } catch {
                if Planner.cancelled(error) || Task.isCancelled { return }
                self.error = "Couldn't plan the trip — " + Http.describe(error)
            }
            self.busy = nil
        }
    }

    /** Plans again after a change to the numbers or the stops (no new route). */
    func recompute() {
        if route == nil { return }
        savedDepart = nil
        planJob?.cancel()
        planJob = Task { [weak self] in
            guard let self = self else { return }
            self.error = nil
            do {
                try await self.compute()
                if self.alts.contains(where: { $0.plan == nil }) { self.startAlts() }
            } catch {
                if Planner.cancelled(error) || Task.isCancelled { return }
                self.error = "Couldn't find chargers — " + Http.describe(error)
            }
            self.busy = nil
        }
    }

    /** Battery use and charging speed for this car (matched to its own trips and fast charges when there are enough). */
    private func context() -> (PlanOptions, Consumption.Model) {
        let kwh = batteryKwh()
        let samples: [Consumption.TripSample] = trips().compactMap { t in
            guard let v = t.avgSpeedKmh, let used = t.kwh ?? t.avgKwhPer100.map({ $0 * t.distanceKm / 100 }) else { return nil }
            return Consumption.TripSample(km: t.distanceKm, kwh: used, speedKmh: v)
        }
        let m = Consumption.fit(samples, kwh)
        if m != model { model = m }
        let quick = ChargeLog.sessions.filter {
            (($0.mode ?? "").lowercased().contains("quick") || ($0.avgKw ?? 0.0) >= 40.0) && $0.endPct - $0.startPct >= 8 && $0.hours * 60 >= 8 && $0.kwh > 0
        }
        let fitSamples = stableSorted(quick) { $0.start > $1.start }.prefix(8).map { ($0.startPct, $0.endPct, $0.hours * 60) }
        let fitted = ChargeCurve.fitMaxKw(Array(fitSamples), kwh)
        let maxKw = userKw > 0 ? Double(userKw) : fitted ?? (kwh >= 68 ? 110.0 : 80.0)
        if carKw != maxKw { carKw = maxKw }
        let count = userKw == 0 && fitted != nil ? fitSamples.count : 0
        if fitCount != count { fitCount = count }
        return (PlanOptions(startPct: Double(startNow()), minPct: minPct, targetPct: targetPct, batteryKwh: kwh, carMaxKw: maxKw), m)
    }

    /// Works out the stops for `r`, then adds what the plan itself doesn't know about: stays at the places the user
    /// passes through, and the wait for car ferries (from the timetable where there is one, else a typical wait).
    private func solve(_ r: RouteData, _ o: PlanOptions, _ m: Consumption.Model, _ ch: [PlanCharger], _ ed: [StopEdit], _ ex: Set<String>,
                       _ prefer: Set<String>, _ vias: [Place], _ stays: [Int]) async throws -> (Plan, [FerryInfo]) {
        await ensureConditions(r)
        try Task.checkCancellation()
        let worked = await Task.detached(priority: .userInitiated) { () -> ([Double], Plan) in
            let e = r.energy(m.factor)
            return (e, TripPlanner.plan(r, e, ch, o, ed, ex, m, prefer))
        }.value
        try Task.checkCancellation()
        let energy = worked.0
        var p = worked.1
        func stayAt(_ i: Int) -> Int { i < stays.count ? stays[i] : 0 }
        // A charging stop right at a via stop is the same wait: count the overlap once.
        var overlap = 0
        for i in vias.indices {
            let st = stayAt(i)
            if st <= 0 { continue }
            overlap += p.stops.filter { Geo.km(vias[i].lat, vias[i].lon, $0.charger.lat, $0.charger.lon) < 1.0 }.map { min($0.minutes, st) }.max() ?? 0
        }
        let start = departMillis()
        var extra = 0.0
        var infos: [FerryInfo] = []
        for f in stableSorted(r.ferries, by: { $0.idx < $1.idx }) {
            let km = r.km[f.idx]
            let charging = p.stops.filter { $0.charger.km <= km && $0.kwh > 0.01 }.reduce(0) { $0 + $1.minutes + 5 }
            var stayed = 0
            for i in vias.indices where r.km[Geo.project(r, vias[i].lat, vias[i].lon).idx] <= km { stayed += stayAt(i) }
            let eta = start + Int64((r.min[f.idx] + Double(charging + stayed) + extra) * 60_000.0)
            let dep: Int64? = await withTimeoutOrNil(13_000) { await PlanApi.ferryDeparture(f, eta) }
            try Task.checkCancellation()
            let wait = dep.map { min(max(Double($0 - eta) / 60_000.0, 0.0), 240.0) } ?? 20.0
            infos.append(FerryInfo(ferry: f, waitMin: wait.roundToInt, departMs: dep))
            extra += wait
        }
        // Battery % along the way: what driving takes, plus what each charging stop puts back.
        var soc = [Double](repeating: 0, count: r.size)
        let byIdx = stableSorted(p.stops.filter { $0.kwh > 0.01 }) { $0.charger.idx < $1.charger.idx }
        var added = 0.0
        var si = 0
        for i in 0..<r.size {
            while si < byIdx.count && byIdx[si].charger.idx <= i { added += byIdx[si].leavePct - byIdx[si].arrivePct; si += 1 }
            soc[i] = min(max(o.startPct - (energy[i] - energy[0]) / o.batteryKwh * 100 + added, 0.0), 100.0)
        }
        // A round trip's total is the driving, charging and ferries: the stay at the far end is left out.
        let farStay = planRound ? (stays.last ?? 0) : 0
        p.totalMin = p.totalMin + Double(stays.reduce(0, +) - farStay - overlap) + extra
        p.socAt = soc
        p.usedKwh = (energy.last ?? 0) - energy[0]
        return (p, infos)
    }

    /** Chargers within 1 km of a via stop are preferred when a stop is needed anyway (a stay never forces charging). */
    private func viaPrefer() -> Set<String> {
        var prefer = Set<String>()
        for v in planVias { for c in chargers where Geo.km(v.lat, v.lon, c.lat, c.lon) < 1.0 { prefer.insert(c.id) } }
        return prefer
    }

    /// The stretches of `r` (point ranges) where a charging stop could be needed. Where the battery is surely above
    /// about half, no charger is looked up. Nil = look at the whole route.
    private func needZones(_ r: RouteData, _ o: PlanOptions, _ m: Consumption.Model) -> [ClosedRange<Int>]? {
        let last = r.size - 1
        if last < 3 || o.targetPct <= 55 { return nil }
        let perPct = o.batteryKwh / 100.0
        let hi = r.energy(m.factor * 1.3)   // uses more: the battery is down to half sooner
        let lo = r.energy(m.factor * 0.8)   // uses less: the car gets furthest before it must stop
        func reach(_ e: [Double], _ from: Int, _ soc: Double, _ limit: Double) -> Int {
            var i = from
            while i < last && soc - (e[i] - e[from]) / perPct >= limit { i += 1 }
            return i
        }
        var raw: [ClosedRange<Int>] = []
        var a = 0, b = 0
        var sa = o.startPct, sb = o.startPct
        for _ in 0..<12 {
            let na = sa < 50.0 ? a : reach(hi, a, sa, 50.0)
            if na >= last { break }
            let nb = max(reach(lo, max(b, na), sb, Double(o.minPct) + 2.0), na)
            raw.append(na...nb)
            if nb >= last { break }
            a = na; b = nb
            sa = min(Double(o.targetPct), 60.0); sb = Double(o.targetPct)
        }
        if raw.isEmpty { return [] }   // the battery stays high all the way
        // Some room on each side, then join stretches that touch.
        let padKm = 15.0
        let padded: [ClosedRange<Int>] = stableSorted(raw.map { (z: ClosedRange<Int>) -> ClosedRange<Int> in
            var f = z.lowerBound
            while f > 0 && r.km[z.lowerBound] - r.km[f] < padKm { f -= 1 }
            var t = z.upperBound
            while t < last && r.km[t] - r.km[z.upperBound] < padKm { t += 1 }
            return f...t
        }) { $0.lowerBound < $1.lowerBound }
        var out: [ClosedRange<Int>] = []
        for z in padded {
            if let l = out.last, z.lowerBound <= l.upperBound { out[out.count - 1] = l.lowerBound...max(l.upperBound, z.upperBound) } else { out.append(z) }
        }
        return out.count == 1 && out[0].lowerBound <= 0 && out[0].upperBound >= last ? nil : out
    }

    /** Hills, wind and temperature along the route, for the hour of departure (looked up once per route and hour; a failed lookup is left out). */
    private func ensureConditions(_ r: RouteData) async {
        let depart = departMillis()
        let key = depart / 3_600_000
        if r.conditionsKey == key { return }
        let c: Conditions? = await withTimeoutOrNil(20_000) { await ConditionsApi.load(r, depart) }
        if Task.isCancelled { return }
        // Keep what we got (heights are kept on the route), but ask again next time while the forecast is missing.
        if c != nil || r.conditions == nil { r.conditions = c }
        r.conditionsKey = missingWeather(r) ? Int64.min : key
    }

    private func missingWeather(_ r: RouteData) -> Bool {
        r.conditions?.hasWeather != true && ConditionsApi.forecastPossible(departMillis())
    }

    private func solveHere(_ r: RouteData, _ o: PlanOptions, _ m: Consumption.Model) async throws -> (Plan, [FerryInfo]) {
        try await solve(r, o, m, chargers, edits, excluded, viaPrefer(), planVias, planStays)
    }

    private func compute() async throws {
        guard let r = route else { return }
        let (o, m) = context()
        if condFor === r, let job = condJob { await job.value }
        try Task.checkCancellation()
        var res = try await solveHere(r, o, m)
        var changed = false
        if !res.0.ok && corridorFor !== r {
            // The car can't make it in one go: look up the fast chargers along the way (once per route).
            busy = "Finding chargers along the route…"
            let raw: [RawCharger]
            let full: Bool
            if prefetchFor === r, let pf = prefetch { raw = try await pf.value; full = prefetchFull }
            else { let z = needZones(r, o, m); raw = try await PlanApi.chargers(r, z); full = z == nil }
            try Task.checkCancellation()
            corridorRaw = raw; corridorFull = full; corridorFor = r; changed = true
        }
        // Chargers right by every stop on the way (best effort): fewer separate stops, and a place to charge during a stay.
        let key = planVias.map { "\($0.lat),\($0.lon)" }.joined(separator: "|")
        if key != viaRawKey {
            var near: [RawCharger] = []
            if !planVias.isEmpty {
                let places = planVias
                near = await withTaskGroup(of: [RawCharger].self) { group -> [RawCharger] in
                    for v in places { group.addTask { (try? await PlanApi.chargersNear(v.lat, v.lon)) ?? [] } }
                    var all: [RawCharger] = []
                    for await part in group { all.append(contentsOf: part) }
                    return all
                }
            }
            try Task.checkCancellation()
            viaRaw = near; viaRawKey = key; changed = true
        }
        if changed {
            chargers = place(corridorRaw + viaRaw, r)
            res = try await solveHere(r, o, m)
        }
        // Not enough with the chargers on the likely stretches: look at the whole route.
        if !res.0.ok && corridorFor === r && !corridorFull {
            busy = "Finding more chargers…"
            let raw = try await PlanApi.chargers(r)
            try Task.checkCancellation()
            corridorRaw = raw; corridorFull = true
            chargers = place(corridorRaw + viaRaw, r)
            res = try await solveHere(r, o, m)
        }
        plan = res.0
        ferryInfo = res.1
        let done = AltRoute(route: r, plan: res.0, raw: corridorFor === r ? corridorRaw : nil, full: corridorFull)
        alts = alts.enumerated().map { $0.offset == altIndex ? done : $0.element }
    }

    /** Works out the other routes in the background, so they can be compared with the chosen one. */
    private func startAlts() {
        altJob?.cancel()
        if alts.count < 2 { return }
        altJob = Task { [weak self] in
            guard let self = self else { return }
            // The chargers for every route are asked for at once; the plans are worked out one by one.
            let (o0, m0) = self.context()
            var fetches: [Int: (full: Bool, job: Task<[RawCharger]?, Never>)] = [:]
            for (i, a) in self.alts.enumerated() where i != self.altIndex && a.plan == nil && a.raw == nil {
                let z = self.needZones(a.route, o0, m0)
                let road = a.route
                fetches[i] = (z == nil, Task.detached { await withTimeoutOrNil(25_000) { try await PlanApi.chargers(road, z) } })
            }
            let count = self.alts.count
            for i in 0..<count {
                if Task.isCancelled || i >= self.alts.count { break }
                let a = self.alts[i]
                if i == self.altIndex || a.plan != nil { continue }
                do {
                    let (o, m) = self.context()
                    var full = a.raw == nil || a.full
                    var raw = a.raw
                    if raw == nil, let f = fetches[i] { full = f.full; raw = await f.job.value }
                    try Task.checkCancellation()
                    var res = try await self.solve(a.route, o, m, self.place(raw ?? [], a.route), [], [], [], self.planVias, self.planStays)
                    if !res.0.ok && !full {
                        let road = a.route
                        raw = await withTimeoutOrNil(25_000) { try await PlanApi.chargers(road) }
                        full = true
                        try Task.checkCancellation()
                        res = try await self.solve(a.route, o, m, self.place(raw ?? [], a.route), [], [], [], self.planVias, self.planStays)
                    }
                    try Task.checkCancellation()
                    let done = AltRoute(route: a.route, plan: res.0, raw: raw, full: full)
                    if i < self.alts.count && self.alts[i].route === a.route { self.alts = self.alts.enumerated().map { $0.offset == i ? done : $0.element } }
                } catch {
                    if Planner.cancelled(error) || Task.isCancelled { break }
                }
            }
            if Task.isCancelled {
                for f in fetches.values { f.job.cancel() }
                return
            }
            self.pickFewestStops()
        }
    }

    private func tripPlaceName(_ p: Place?) -> String {
        guard let p = p else { return "" }
        return p.detail.isEmpty && (p.name == "Car's position" || p.name == "My position") ? L10n.tr(p.name) : p.name
    }

    /** "Home → Oslo", or "Oslo ⇄" for a round trip. */
    private func tripName() -> String {
        planRound ? tripPlaceName(planVias.last) + " ⇄" : tripPlaceName(planFrom) + " → " + tripPlaceName(planTo)
    }

    /// Saves the plan that is showing. With `asPlanned` the whole plan is kept and opens exactly as it is now;
    /// otherwise only the places, and it is planned again from the car's position and charge when opened.
    @discardableResult
    func saveTrip(_ asPlanned: Bool = true) -> Bool {
        guard let r = route, let p = plan, p.ok else { return false }
        let dest = planRound ? planVias.last : planTo
        let viaList = JSONArray()
        for v in planRound ? Array(planVias.dropLast()) : planVias { viaList.put(PlanStore.place(v)) }
        let stayList = JSONArray()
        for s in planRound ? Array(planStays.dropLast()) : planStays { stayList.put(s) }
        let setup = JSONObject().put("round", planRound).put("destStay", destStay).put("vias", viaList).put("stays", stayList)
        if let f = from { setup.put("from", PlanStore.place(f)) }
        if let d = dest { setup.put("to", PlanStore.place(d)) }
        // The plan in full, so it opens exactly as it is now, without asking any server.
        if asPlanned {
            let allVias = JSONArray()
            for v in planVias { allVias.put(PlanStore.place(v)) }
            let allStays = JSONArray()
            for s in planStays { allStays.put(s) }
            let ferries = JSONArray()
            for f in ferryInfo { ferries.put(JSONObject().put("i", f.ferry.idx).put("w", f.waitMin).put("d", f.departMs ?? -1)) }
            let full = JSONObject().put("route", PlanStore.route(r)).put("plan", PlanStore.plan(p))
                .put("planVias", allVias).put("planStays", allStays)
                .put("depart", departMillis()).put("startPct", startPct ?? -1).put("minPct", minPct).put("targetPct", targetPct)
                .put("ferries", ferries)
            if let f = planFrom { full.put("planFrom", PlanStore.place(f)) }
            if let t = planTo { full.put("planTo", PlanStore.place(t)) }
            setup.put("full", full)
        }
        SavedTrips.add(SavedTrip(id: nowMillis(), name: tripName(), totalKm: r.totalKm, stops: p.stops.count, setup: setup))
        savedTrips = SavedTrips.all()
        return true
    }

    /** Start from where the car is now (or this phone, without the car's position). Plans again when a plan is showing. */
    func startAtCar() { from = nil; if route != nil { go() } }

    func deleteTrip(_ id: Int64) { SavedTrips.delete(id); savedTrips = SavedTrips.all() }

    /** Shows a saved trip: exactly as it was planned when it was saved that way, else planned again from the car's position and charge now. */
    func openTrip(_ t: SavedTrip) {
        let su = t.setup
        guard let dest = su.optJSONObject("to") else { return }
        func places(_ a: JSONArray?) -> [Place] { (a?.objects() ?? []).map { PlanStore.place($0) } }
        func ints(_ a: JSONArray?) -> [Int] { a.map { arr in (0..<arr.length()).map { arr.optInt($0) } } ?? [] }
        guard let full = su.optJSONObject("full") else {
            from = su.optJSONObject("from").map { PlanStore.place($0) }
            to = PlanStore.place(dest)
            startPct = nil; departAt = nil; savedDepart = nil
            let vs = places(su.optJSONArray("vias"))
            let ss = ints(su.optJSONArray("stays"))
            vias = vs
            stays = vs.indices.map { $0 < ss.count ? ss[$0] : 0 }
            roundTrip = su.optBoolean("round"); destStay = su.optInt("destStay", 30)
            go()
            return
        }
        guard let rj = full.optJSONObject("route"), let pj = full.optJSONObject("plan"), let r = PlanStore.route(rj), let pl = PlanStore.plan(pj) else {
            error = "Couldn't open the saved trip"
            return
        }
        planJob?.cancel(); altJob?.cancel(); prefetch?.cancel(); prefetch = nil; prefetchFor = nil; condJob?.cancel()
        let pVias = places(full.optJSONArray("planVias"))
        let pStays = ints(full.optJSONArray("planStays"))
        let round = su.optBoolean("round")
        let start = full.optJSONObject("planFrom").map { PlanStore.place($0) }
        // Where the trip started, as a fixed place (the car's position then, if it started there).
        from = start.map { (first: Place) -> Place in
            var p = first
            if p.detail.isEmpty && (p.name == "Car's position" || p.name == "My position") { p.name = "Where the car was" }
            return p
        }
        to = PlanStore.place(dest)
        vias = round ? Array(pVias.dropLast()) : pVias
        stays = round ? Array(pStays.dropLast()) : pStays
        roundTrip = round; destStay = su.optInt("destStay", 30)
        let sp = full.optInt("startPct", -1)
        startPct = sp >= 0 ? sp : nil
        minPct = full.optInt("minPct", minPct); targetPct = full.optInt("targetPct", targetPct)
        let dep = full.optLong("depart")
        savedDepart = dep > 0 ? dep : nil
        ferryInfo = (full.optJSONArray("ferries")?.objects() ?? []).compactMap { (o: JSONObject) -> FerryInfo? in
            guard let f = r.ferries.first(where: { $0.idx == o.optInt("i") }) else { return nil }
            let d = o.optLong("d")
            return FerryInfo(ferry: f, waitMin: o.optInt("w"), departMs: d > 0 ? d : nil)
        }
        edits = []; excluded = []
        route = r; plan = pl
        planFrom = start ?? from
        planTo = full.optJSONObject("planTo").map { PlanStore.place($0) }
        planRound = round; planVias = pVias; planStays = pStays
        var seen = Set<String>()
        chargers = pl.stops.flatMap { [$0.charger] + $0.alternatives }.filter { seen.insert($0.id).inserted }
        corridorFor = r; corridorRaw = []; corridorFull = false
        viaRawKey = planVias.map { "\($0.lat),\($0.lon)" }.joined(separator: "|"); viaRaw = []
        alts = [AltRoute(route: r, plan: pl, raw: nil)]; altIndex = 0; userPicked = true; autoPicked = true
        error = nil; busy = nil; editing = false
    }

    /** Minutes spent at the far end of a round trip (not part of the trip's total time). */
    var farStay: Int { planRound ? (planStays.last ?? 0) : 0 }

    /** The other routes' plans are out of date after a change to the numbers. */
    private func staleAlts() {
        alts = alts.enumerated().map { $0.offset == altIndex ? $0.element : AltRoute(route: $0.element.route, plan: nil, raw: $0.element.raw, full: $0.element.full) }
    }

    /** Right after planning, moves to the route that needs the fewest charging stops (then the quickest). */
    private func pickFewestStops() {
        if userPicked || autoPicked { return }
        guard let cur = plan else { return }
        func stops(_ p: Plan) -> Int { p.stops.filter { $0.kwh > 0.01 }.count }
        // Fewest charging stops first. Then the one that uses clearly less energy (less driving, less charging),
        // and only when that is about even, the quicker one.
        func beats(_ a: Plan, _ b: Plan) -> Bool {
            if !b.ok { return a.ok }
            if !a.ok { return false }
            if stops(a) != stops(b) { return stops(a) < stops(b) }
            if a.usedKwh < b.usedKwh * 0.92 { return true }
            if b.usedKwh < a.usedKwh * 0.92 { return false }
            return a.totalMin < b.totalMin - 1
        }
        var best: Int? = nil
        var bestPlan = cur
        for i in alts.indices where i != altIndex {
            guard let pl = alts[i].plan else { continue }
            if beats(pl, bestPlan) { best = i; bestPlan = pl }
        }
        autoPicked = true
        if let b = best { switchRoute(b) }
    }

    /** Switches to another of the routes found (the user's choice). */
    func selectRoute(_ i: Int) { userPicked = true; switchRoute(i) }

    private func switchRoute(_ i: Int) {
        if i == altIndex || !alts.indices.contains(i) { return }
        let a = alts[i]
        planJob?.cancel(); altJob?.cancel()
        altIndex = i; route = a.route; edits = []; excluded = []
        corridorRaw = a.raw ?? []; corridorFor = a.raw != nil ? a.route : nil; corridorFull = a.full
        viaRawKey = ""; viaRaw = []; ferryInfo = []
        prefetch?.cancel(); prefetch = nil; prefetchFor = nil
        chargers = place(corridorRaw, a.route)
        planJob = Task { [weak self] in
            guard let self = self else { return }
            self.error = nil
            do {
                try await self.compute()
                self.startAlts()
            } catch {
                if Planner.cancelled(error) || Task.isCancelled { return }
                self.error = "Couldn't find chargers — " + Http.describe(error)
            }
            self.busy = nil
        }
    }

    /** Leave at a set time (nil = now). A time in the past means now. */
    func setDepart(_ ms: Int64?) {
        savedDepart = nil
        if let ms = ms, ms > nowMillis() + 60_000 { departAt = ms } else { departAt = nil }
        staleAlts(); recompute()
    }

    private func cellKey(_ cy: Int64, _ cx: Int64) -> Int64 { cy * 4_000_000 + cx }
    private func cell(_ v: Double, _ size: Double) -> Int64 { Int64((v / size).rounded(.down)) }

    /** Each time the route comes within 2.5 km of a point: the closest point of that pass and how far off. */
    private func passes(_ r: RouteData, _ grid: [Int64: [Int]], _ lat: Double, _ lon: Double) -> [(Int, Double)] {
        let cy = cell(lat, 0.03)
        let cx = cell(lon, 0.06)
        var near: [Int] = []
        for a in -1...1 { for b in -1...1 { if let l = grid[cellKey(cy + Int64(a), cx + Int64(b))] { near.append(contentsOf: l) } } }
        near.sort()
        var out: [(Int, Double)] = []
        var best = -1
        var bestD = Double.greatestFiniteMagnitude
        var lastNear = -1.0
        for i in near {
            if abs(r.lat[i] - lat) > 0.03 || abs(r.lon[i] - lon) > 0.06 { continue }
            let d = Geo.km(lat, lon, r.lat[i], r.lon[i])
            if d > 2.5 { continue }
            if best >= 0 && r.km[i] - lastNear > 15 { out.append((best, bestD)); best = -1; bestD = Double.greatestFiniteMagnitude }
            if d < bestD { best = i; bestD = d }
            lastNear = r.km[i]
        }
        if best >= 0 { out.append((best, bestD)) }
        return out
    }

    /** Puts chargers on the route, drops doubles and far-off ones, and looks up prices. */
    private func place(_ raw: [RawCharger], _ r: RouteData) -> [PlanCharger] {
        var out: [PlanCharger] = []
        // Route points by small grid cell (0.03 by 0.06 degrees), so a charger only looks at the points near it.
        var grid: [Int64: [Int]] = [:]
        for i in 0..<r.size { grid[cellKey(cell(r.lat[i], 0.03), cell(r.lon[i], 0.06)), default: []].append(i) }
        var seen: [Int64: [RawCharger]] = [:]   // accepted chargers by cell, to drop doubles within 150 m
        for c in stableSorted(raw, by: { $0.kw * 100 + Double($0.points) > $1.kw * 100 + Double($1.points) }) {
            let cy = cell(c.lat, 0.01)
            let cx = cell(c.lon, 0.02)
            var dup = false
            search: for a in -1...1 {
                for b in -1...1 {
                    for o in seen[cellKey(cy + Int64(a), cx + Int64(b))] ?? [] where Geo.km(o.lat, o.lon, c.lat, c.lon) < 0.15 { dup = true; break search }
                }
            }
            if dup { continue }
            let hits = passes(r, grid, c.lat, c.lon)
            if hits.isEmpty { continue }
            seen[cellKey(cy, cx), default: []].append(c)
            // A route within one country uses that country; across a border each stop is priced in its own country.
            let price = prices.find(priceCountry.isEmpty ? Prices.countryAt(c.lat, c.lon) : priceCountry, c.name + " " + c.operator, c.chargeTag)
            // A route that passes the same charger twice (a round trip on the same road) can use it both ways.
            for (n, hit) in hits.enumerated() {
                out.append(PlanCharger(id: n == 0 ? c.id : "\(c.id)@\(n)", name: c.name, operator: c.operator, lat: c.lat, lon: c.lon, kw: c.kw, points: c.points,
                                       idx: hit.0, km: r.km[hit.0], offKm: hit.1, price: price?.0, currency: price?.1 ?? "", free: c.free))
            }
        }
        return stableSorted(out) { $0.km < $1.km }
    }

    // ---------------- changes to the plan ----------------

    func setStart(_ pct: Int?) { startPct = pct.map { min(max($0, 1), 100) }; staleAlts(); recompute() }
    func setMin(_ pct: Int) { minPct = min(max(pct, 5), 50); settings.setRaw("planMin", String(minPct)); staleAlts(); recompute() }
    func setTarget(_ pct: Int) { targetPct = min(max(pct, 50), 100); settings.setRaw("planTarget", String(targetPct)); staleAlts(); recompute() }
    /** The car's top charging speed for the plan; 0 = work it out again from the car's own fast charges. */
    func setKw(_ kw: Int) { userKw = kw <= 0 ? 0 : min(max(kw, 20), 350); settings.setRaw("planKw", String(userKw)); staleAlts(); recompute() }
    /** One step (10 kW) up or down from the top speed in use now. */
    func stepKw(_ up: Bool) {
        let now = userKw > 0 ? userKw : ((carKw > 0 ? carKw : 80.0) / 10).roundToInt * 10
        setKw(now + (up ? 10 : -10))
    }

    /** The charging stops and the places on the way, in the order they come along the route. */
    private func waypoints() -> [(Double, Double)] {
        guard let r = route, let pl = plan else { return [] }
        var points: [(idx: Int, lat: Double, lon: Double)] = pl.stops.map { (idx: $0.charger.idx, lat: $0.charger.lat, lon: $0.charger.lon) }
        for v in planVias { points.append((idx: Geo.project(r, v.lat, v.lon).idx, lat: v.lat, lon: v.lon)) }
        return stableSorted(points) { $0.idx < $1.idx }.map { ($0.lat, $0.lon) }
    }

    private static func ll(_ lat: Double, _ lon: Double) -> String { "\(Fmt.fixed(lat, 6)),\(Fmt.fixed(lon, 6))" }

    /**
     * The planned trip as a Google Maps link: the charging stops and the places on the way as stops, in the order
     * they come along the route (Google takes up to 9). Without a start chosen by hand, Google starts where the phone is.
     */
    func googleMapsUrl() -> String? {
        guard route != nil, plan != nil, let dest = planTo else { return nil }
        let way = waypoints().prefix(9).map { Planner.ll($0.0, $0.1) }
        var u = "https://www.google.com/maps/dir/?api=1&travelmode=driving"
        if let f = planFrom, f.name != "Car's position", f.name != "My position" { u += "&origin=" + Planner.ll(f.lat, f.lon) }
        u += "&destination=" + Planner.ll(dest.lat, dest.lon)
        if !way.isEmpty { u += "&waypoints=" + (way.joined(separator: "|").addingPercentEncoding(withAllowedCharacters: .alphanumerics) ?? "") }
        return u
    }

    /** Apple Maps takes one destination: the first stop on the way (a charger or a place), else the destination. */
    func appleMapsUrl() -> (url: String, firstStop: Bool)? {
        guard route != nil, plan != nil, let dest = planTo else { return nil }
        let first = waypoints().first
        let to = first ?? (dest.lat, dest.lon)
        return ("https://maps.apple.com/?daddr=" + Planner.ll(to.0, to.1) + "&dirflg=d", first != nil)
    }

    private func put(_ e: StopEdit) {
        let old = edits.first { $0.chargerId == e.chargerId }
        // Keep what was already set for this stop (its own "charge to" and its break go together).
        edits = edits.filter { $0.chargerId != e.chargerId } + [StopEdit(chargerId: e.chargerId, targetPct: e.targetPct ?? old?.targetPct, minutes: e.minutes ?? old?.minutes)]
        recompute()
    }
    /** Charge to this much at a stop. */
    func chargeTo(_ id: String, _ pct: Int) { put(StopEdit(chargerId: id, targetPct: min(max(pct, 5), 100))) }
    /** Stay this long at a stop. */
    func stayFor(_ id: String, _ minutes: Int) { put(StopEdit(chargerId: id, minutes: min(max(minutes, 5), 180))) }
    /** Charge at this charger for as long as the stay lasts (the tip under a via stop). */
    func chargeDuringStay(_ id: String, _ minutes: Int) { excluded.remove(id); put(StopEdit(chargerId: id, minutes: min(max(minutes, 5), 180))) }
    /** Stop at a charger the user picked. */
    func addStop(_ id: String) { excluded.remove(id); put(StopEdit(chargerId: id)) }
    /** Don't stop here; another charger is found if one is needed. */
    func removeStop(_ id: String) { edits = edits.filter { $0.chargerId != id }; excluded.insert(id); recompute() }
    /** Stop at another charger instead of this one. */
    func swapStop(_ oldId: String, _ newId: String) {
        let old = edits.first { $0.chargerId == oldId }
        edits = edits.filter { $0.chargerId != oldId && $0.chargerId != newId } + [StopEdit(chargerId: newId, targetPct: old?.targetPct, minutes: old?.minutes)]
        excluded.insert(oldId); excluded.remove(newId)
        recompute()
    }
    var changed: Bool { !edits.isEmpty || !excluded.isEmpty }
    func resetStops() { edits = []; excluded = []; recompute() }

    func addVia() {
        if vias.count >= 3 { return }
        vias.append(nil)
        var s = Array(stays.prefix(vias.count - 1))
        while s.count < vias.count { s.append(0) }
        stays = s
    }
    func setVia(_ i: Int, _ place: Place?) { if vias.indices.contains(i) { vias[i] = place } }

    /// A stop on the way that was dragged to another place on the map (`k` counts `planVias`, not the destination of
    /// a round trip): the stop moves there, gets the address of that place, and the route is found again.
    func dragStop(_ k: Int, _ lat: Double, _ lon: Double) {
        let shown = vias.indices.filter { vias[$0] != nil }
        if !shown.indices.contains(k) || k >= planVias.count - (planRound ? 1 : 0) { return }
        let i = shown[k]
        guard let old = vias[i] else { return }
        Task { [weak self] in
            let name = (try? await Geocoder.reverse(lat, lon)) ?? nil
            guard let self = self, i < self.vias.count, self.vias[i] == old else { return }
            let label = name ?? String(format: "%.5f, %.5f", locale: Locale(identifier: "en_US_POSIX"), lat, lon)
            self.setVia(i, Place(name: label, detail: "", lat: lat, lon: lon, country: old.country))
            self.go()
        }
    }

    /** The place at a point the user held on the map: its address, or its coordinates when there is none. */
    func placeAt(_ lat: Double, _ lon: Double) async -> Place {
        // The run that takes the app's pictures asks nobody.
        let name = ProcessInfo.processInfo.arguments.contains("-demo") ? nil : ((try? await Geocoder.reverse(lat, lon)) ?? nil)
        return Place(name: name ?? Planner.coordinates(lat, lon), detail: "", lat: lat, lon: lon)
    }
    static func coordinates(_ lat: Double, _ lon: Double) -> String {
        String(format: "%.5f, %.5f", locale: Locale(identifier: "en_US_POSIX"), lat, lon)
    }

    /** Plans a new trip from the car to `place`, leaving any trip that is open. */
    func driveTo(_ place: Place) {
        close()
        from = nil; vias = []; stays = []; roundTrip = false; departAt = nil
        to = place
        open = true; editing = true
        go()
    }

    /** Room for one more stop on the way. */
    var canAddStop: Bool { vias.filter { $0 != nil }.count < 3 }

    /** Adds `place` as a stop on the trip on show, where it comes along the road, and finds the route again. */
    func addVia(_ place: Place) {
        guard let r = route, canAddStop else { return }
        var list: [(Place, Int)] = []
        for (i, v) in vias.enumerated() { if let v = v { list.append((v, i < stays.count ? stays[i] : 0)) } }
        let at = Geo.project(r, place.lat, place.lon).0
        let before = list.firstIndex { Geo.project(r, $0.0.lat, $0.0.lon).0 > at }
        list.insert((place, 0), at: before ?? list.count)
        vias = list.map { $0.0 }
        stays = list.map { $0.1 }
        go()
    }

    func removeVia(_ i: Int) {
        if !vias.indices.contains(i) { return }
        vias.remove(at: i)
        if stays.indices.contains(i) { stays.remove(at: i) }
    }

    /** How long to stay at a via stop. A plan that is showing is worked out again at once (no new route needed). */
    func setStay(_ i: Int, _ minutes: Int) {
        if !vias.indices.contains(i) { return }
        var list = stays
        while list.count < vias.count { list.append(0) }
        list[i] = min(max(minutes, 0), 480)
        stays = list
        let shown = vias.indices.filter { vias[$0] != nil }
        if route != nil && shown.count + (planRound ? 1 : 0) == planVias.count {
            planStays = shown.map { $0 < stays.count ? stays[$0] : 0 } + (planRound ? [destStay] : [])
            recompute()
        }
    }

    /// Minutes from departure until the car gets to a point on the route: driving, charging stops, ferry waits and
    /// stays at earlier stops on the way. Nil without a plan.
    func minutesTo(_ lat: Double, _ lon: Double) -> Double? {
        guard let r = route, let pl = plan else { return nil }
        let idx = Geo.project(r, lat, lon).idx
        let km = r.km[idx]
        let charging = pl.stops.filter { $0.kwh > 0.01 && $0.charger.idx < idx }.reduce(0.0) { $0 + Double($1.minutes) }
        let ferries = ferryInfo.filter { $0.ferry.idx < idx }.reduce(0.0) { $0 + Double($1.waitMin) }
        var stayed = 0.0
        for i in planVias.indices {
            let k = r.km[Geo.project(r, planVias[i].lat, planVias[i].lon).idx]
            if k < km - 0.05 { stayed += Double(i < planStays.count ? planStays[i] : 0) }
        }
        return r.min[idx] + charging + ferries + stayed
    }

    /** Round trip on or off; a plan that is showing is worked out again. */
    func setRound(_ on: Bool) {
        roundTrip = on
        if route != nil { go() }
    }

    /** How long to stay at the destination on a round trip. */
    func changeDestStay(_ minutes: Int) {
        destStay = min(max(minutes, 0), 720)
        if route != nil && planRound && !planStays.isEmpty { planStays = Array(planStays.dropLast()) + [destStay]; recompute() }
    }

    /// Moves a stop one place up or down. Positions count the stops on the way and then the destination, so a stop
    /// can become the destination and the other way round. A plan that is showing is worked out again.
    func moveStop(_ fromPos: Int, _ toPos: Int) {
        guard let d = to else { return }
        var list: [(Place?, Int)] = vias.enumerated().map { ($0.element, $0.offset < stays.count ? stays[$0.offset] : 0) } + [(Optional(d), 0)]
        if !list.indices.contains(fromPos) || !list.indices.contains(toPos) || fromPos == toPos { return }
        let moved = list.remove(at: fromPos)
        list.insert(moved, at: toPos)
        let last = list.removeLast()
        guard let newDest = last.0 else { return }   // an empty stop can't be the destination
        to = newDest
        vias = list.map { $0.0 }
        stays = list.map { $0.1 }
        if route != nil { go() }
    }

    func swapEnds() {
        guard let b = to else { return }
        vias = vias.reversed()
        stays = stays.reversed()
        to = from ?? origin()
        from = b
    }

    /** Closes the planner and takes the route off the map. */
    func close() {
        planJob?.cancel(); searchJob?.cancel(); altJob?.cancel()
        alts = []; altIndex = 0; ferryInfo = []
        open = false; editing = true; busy = nil; error = nil
        prefetch?.cancel(); prefetch = nil; prefetchFor = nil
        route = nil; plan = nil; chargers = []; corridorFor = nil; corridorRaw = []; viaRawKey = ""; viaRaw = []; edits = []; excluded = []
        results = []; searching = false
    }
}

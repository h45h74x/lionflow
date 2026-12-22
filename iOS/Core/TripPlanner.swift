import Foundation

// The trip planner's own arithmetic: a port of the Android app's plan/TripPlanner.kt, function by function.

/** An address or point the user can drive from or to. */
struct Place: Equatable {
    var name: String
    var detail: String
    var lat: Double
    var lon: Double
    var country: String = ""
}

/** A car ferry on the route: the quay it leaves from and arrives at, the crossing time, and where along the route it starts. */
struct Ferry: Equatable {
    var name: String
    var aLat: Double
    var aLon: Double
    var bLat: Double
    var bLon: Double
    var minutes: Double
    var idx: Int
    var endIdx: Int = -1
}

/** A driving route: every point with the distance and driving time up to it, and the speed on the stretch before it. */
final class RouteData: @unchecked Sendable {
    let lat: [Double]
    let lon: [Double]
    let km: [Double]
    let min: [Double]
    let speed: [Double]
    /** Car ferries on the way (their crossing time is already in `min`). */
    var ferries: [Ferry] = []
    /** What hills, wind and temperature do on this route (nil until looked up, or when that failed). */
    var conditions: Conditions?
    /** The hour of departure `conditions` was looked up for. */
    var conditionsKey: Int64 = Int64.min
    /** Heights along the route (distance, metres); the same whatever the departure time. */
    var elevation: (km: [Double], m: [Double])?

    init(_ lat: [Double], _ lon: [Double], _ km: [Double], _ min: [Double], _ speed: [Double]) {
        self.lat = lat
        self.lon = lon
        self.km = km
        self.min = min
        self.speed = speed
    }

    var size: Int { lat.count }
    var totalKm: Double { size == 0 ? 0.0 : km[size - 1] }
    var totalMin: Double { size == 0 ? 0.0 : min[size - 1] }

    /** There and back on the same road: the route followed by itself in reverse (ferries included). */
    func roundTrip() -> RouteData {
        let n = size
        if n < 2 { return self }
        let m = 2 * n - 1
        var la = [Double](repeating: 0, count: m)
        var lo = la, k = la, t = la, v = la
        for i in 0..<n { la[i] = lat[i]; lo[i] = lon[i]; k[i] = km[i]; t[i] = min[i]; v[i] = speed[i] }
        for j in n..<m {
            let o = m - 1 - j
            la[j] = lat[o]; lo[j] = lon[o]
            k[j] = k[j - 1] + (km[o + 1] - km[o]); t[j] = t[j - 1] + (min[o + 1] - min[o]); v[j] = speed[o + 1]
        }
        let r = RouteData(la, lo, k, t, v)
        r.ferries = ferries + ferries.map { f in
            let e = f.endIdx > f.idx ? f.endIdx : f.idx + 1
            return Ferry(name: f.name, aLat: f.bLat, aLon: f.bLon, bLat: f.aLat, bLon: f.aLon, minutes: f.minutes, idx: max(m - 1 - e, 0), endIdx: m - 1 - f.idx)
        }
        return r
    }

    /** The part of the route from point `from` to point `to` (inclusive), as a route of its own. */
    func slice(_ from: Int, _ to: Int) -> RouteData {
        RouteData(Array(lat[from...to]), Array(lon[from...to]), Array(km[from...to]), Array(min[from...to]), Array(speed[from...to]))
    }

    /** Energy used up to each point (kWh) for a car with this consumption factor. */
    func energy(_ factor: Double) -> [Double] {
        var e = [Double](repeating: 0, count: size)
        let c = conditions
        // On a ferry the car is parked: no driving energy.
        var onBoat = [Bool](repeating: false, count: size)
        for f in ferries where f.endIdx > f.idx {
            let last = Swift.min(f.endIdx, size - 1)
            if f.idx + 1 <= last { for i in (f.idx + 1)...last { onBoat[i] = true } }
        }
        if size < 2 { return e }
        for i in 1..<size {
            if onBoat[i] { e[i] = e[i - 1]; continue }
            let base = (km[i] - km[i - 1]) * Consumption.shape(speed[i]) / 100.0 * factor
            // Cold (or heat) scales the use; hills and wind add or take off. A steep downhill can give energy back (regeneration).
            let seg: Double
            if let c = c { seg = base * c.tempMul[i] + c.extraKwh[i] } else { seg = base }
            e[i] = e[i - 1] + seg
        }
        return e
    }

    /// - segM: metres per stretch between two points (or nil: measured from the coordinates)
    /// - segS: seconds per stretch (or nil: the total time spread evenly)
    /// - totalSec: the route's driving time, which also counts turns and junctions
    static func build(_ lat: [Double], _ lon: [Double], _ segM: [Double]?, _ segS: [Double]?, _ totalSec: Double) -> RouteData {
        let n = lat.count
        var km = [Double](repeating: 0, count: n)
        var mins = km, speed = km
        if n < 2 { return RouteData(lat, lon, km, mins, speed) }
        let useSeg = segM != nil && segS != nil && segM!.count == n - 1 && segS!.count == n - 1
        let d: [Double] = (0..<(n - 1)).map { i in useSeg ? segM![i] / 1000.0 : Geo.km(lat[i], lon[i], lat[i + 1], lon[i + 1]) }
        let total = Swift.max(d.reduce(0, +), 0.001)
        let rawSec = useSeg ? segS!.reduce(0, +) : 0.0
        let avg = totalSec > 0 ? total / (totalSec / 3600.0) : 70.0
        // Stretch times leave out junctions and turns: stretch them to the route's own total.
        let scale = useSeg && rawSec > 0 && totalSec > 0 ? Swift.min(Swift.max(totalSec / rawSec, 1.0), 1.4) : 1.0
        for i in 1..<n {
            let dk = d[i - 1]
            let v: Double
            if useSeg && segS![i - 1] > 0.05 { v = Swift.min(Swift.max(dk / (segS![i - 1] / 3600.0), 10.0), 150.0) } else { v = Swift.min(Swift.max(avg, 10.0), 150.0) }
            km[i] = km[i - 1] + dk
            mins[i] = mins[i - 1] + (useSeg ? segS![i - 1] * scale : dk / avg * 3600.0) / 60.0
            speed[i] = v
        }
        speed[0] = speed[1]
        return RouteData(lat, lon, km, mins, speed)
    }
}

enum Geo {
    private static func rad(_ d: Double) -> Double { d * Double.pi / 180.0 }

    /** Distance in km; fine for the short distances it is used for. */
    static func km(_ lat1: Double, _ lon1: Double, _ lat2: Double, _ lon2: Double) -> Double {
        let dy = (lat2 - lat1) * 110.57
        let dx = (lon2 - lon1) * 111.32 * cos(rad((lat1 + lat2) / 2))
        return (dx * dx + dy * dy).squareRoot()
    }

    /** The route point closest to a place: its index and how far off the route the place is (km). */
    static func project(_ r: RouteData, _ lat: Double, _ lon: Double) -> (idx: Int, off: Double) {
        let cosLat = cos(rad(lat)) * 111.32
        var best = 0
        var bestD = Double.greatestFiniteMagnitude
        for i in 0..<r.size {
            let dy = (r.lat[i] - lat) * 110.57
            if abs(dy) > bestD { continue }
            let dx = (r.lon[i] - lon) * cosLat
            let d = dx * dx + dy * dy
            if bestD == Double.greatestFiniteMagnitude || d < bestD * bestD { bestD = d.squareRoot(); best = i }
        }
        return (best, bestD)
    }

    /** Google/OSRM encoded polyline. Returns lat and lon arrays. */
    static func decodePolyline(_ s: String, _ precision: Int = 6) -> (lat: [Double], lon: [Double]) {
        let f = pow(10.0, Double(precision))
        let bytes = Array(s.utf8)
        var lats: [Double] = []
        var lons: [Double] = []
        var i = 0
        var lat: Int64 = 0
        var lon: Int64 = 0
        while i < bytes.count {
            for k in 0...1 {
                var shift: Int64 = 0
                var result: Int64 = 0
                while i < bytes.count {
                    let b = Int64(bytes[i]) - 63
                    i += 1
                    result |= (b & 0x1f) << shift
                    shift += 5
                    if b < 0x20 { break }
                }
                let delta = (result & 1) != 0 ? ~(result >> 1) : result >> 1
                if k == 0 { lat += delta } else { lon += delta }
            }
            lats.append(Double(lat) / f)
            lons.append(Double(lon) / f)
        }
        return (lats, lons)
    }
}

/** How much the car uses at different speeds, tuned with the car's own longest trips. */
enum Consumption {
    struct TripSample { var km: Double; var kwh: Double; var speedKmh: Double }

    /// - factor: this car against the reference curve
    /// - trips: how many of the car's trips it is built on (0 = none)
    struct Model: Equatable {
        var factor: Double
        var trips: Int
        func at(_ speedKmh: Double) -> Double { Consumption.shape(speedKmh) * factor }
    }

    /** kWh/100 km at a steady speed for a reference family EV: rolling and drivetrain, air drag (v²), and heating/electronics (a fixed load). */
    static func shape(_ speedKmh: Double) -> Double {
        let v = Swift.min(Swift.max(speedKmh, 15.0), 150.0)
        return 9.0 + 0.00105 * v * v + 150.0 / v
    }

    static func fit(_ samples: [TripSample], _ batteryKwh: Double) -> Model {
        let base = (1.0...60.0).contains(batteryKwh) ? 0.85 : 1.0
        let ok = samples.filter { $0.km >= 8 && $0.kwh > 0.3 && (15.0...150.0).contains($0.speedKmh) && (6.0...60.0).contains($0.kwh / $0.km * 100) }
        if ok.count < 3 { return Model(factor: base, trips: 0) }
        let longest = stableSorted(ok) { $0.km > $1.km }
        // The longest trips say most about a road trip: everything over 40 km, or else the longest third.
        let long = longest.filter { $0.km >= 40 }
        let use = long.count >= 5 ? Array(long.prefix(25)) : Array(longest.prefix(Swift.min(Swift.max(5, ok.count / 3), 25)))
        let actual = use.reduce(0.0) { $0 + $1.kwh }
        // A trip's average speed hides its fast stretches, where most energy goes: count it a little higher.
        let predicted = use.reduce(0.0) { $0 + $1.km * shape($1.speedKmh * 1.1) / 100.0 }
        return Model(factor: Swift.min(Swift.max(actual / predicted, 0.6), 1.8), trips: use.count)
    }
}

/** How fast the car takes power at a fast charger: full power when low, tapering off towards full. */
enum ChargeCurve {
    static func power(_ soc: Double, _ chargerKw: Double, _ carMaxKw: Double) -> Double {
        let f: Double
        // Above about 75 % the power falls off fast: 80–85 % takes about twice as long as 60–65 %.
        if soc < 8 { f = 0.9 } else if soc < 20 { f = 1.0 } else if soc < 75 { f = 1.0 - (soc - 20) / 60 * 0.65 }
        else if soc < 80 { f = 0.404 - (soc - 75) / 5 * 0.124 } else if soc < 90 { f = 0.28 - (soc - 80) / 10 * 0.12 } else { f = 0.16 - (soc - 90) / 10 * 0.10 }
        return Swift.max(Swift.min(chargerKw, carMaxKw * f), 3.0)
    }

    static func minutes(_ from: Double, _ to: Double, _ batteryKwh: Double, _ chargerKw: Double, _ carMaxKw: Double) -> Double {
        var m = 0.0
        var s = from
        while s < to - 1e-6 {
            let step = Swift.min(1.0, to - s)
            m += step / 100 * batteryKwh / power(s + step / 2, chargerKw, carMaxKw) * 60
            s += step
        }
        return m
    }

    /// The car's top charging power that makes the model match the user's own fast charges: each sample is
    /// (from %, to %, minutes it really took). Nil when there are too few to say.
    static func fitMaxKw(_ samples: [(Double, Double, Double)], _ batteryKwh: Double) -> Double? {
        if samples.count < 2 { return nil }
        let actual = samples.reduce(0.0) { $0 + $1.2 }
        func model(_ max: Double) -> Double { samples.reduce(0.0) { $0 + minutes($1.0, $1.1, batteryKwh, 350.0, max) } }
        var lo = 30.0
        var hi = 250.0
        if actual >= model(lo) { return lo }
        if actual <= model(hi) { return hi }
        for _ in 0..<30 {
            let mid = (lo + hi) / 2
            if model(mid) > actual { lo = mid } else { hi = mid }
        }
        return (lo + hi) / 2
    }

    static func pctAfter(_ from: Double, _ minutes: Double, _ batteryKwh: Double, _ chargerKw: Double, _ carMaxKw: Double) -> Double {
        var s = from
        var left = minutes
        while s < 100 && left > 0 {
            let step = Swift.min(1.0, 100 - s)
            let t = step / 100 * batteryKwh / power(s + step / 2, chargerKw, carMaxKw) * 60
            if t > left { s += step * left / t; break }
            left -= t
            s += step
        }
        return Swift.min(s, 100.0)
    }
}

/** A fast charger near the route. */
struct PlanCharger: Equatable, Identifiable {
    var id: String
    var name: String
    var `operator`: String
    var lat: Double
    var lon: Double
    /** Highest power in kW; 0 = not known. */
    var kw: Double
    var points: Int
    /** The nearest route point, how far along the route that is, and how far off the route the charger is. */
    var idx: Int
    var km: Double
    var offKm: Double
    var price: Double? = nil
    var currency: String = ""
    /** Charge points free right now, when known. */
    var free: Int? = nil
}

/** A stop the user chose, or changed: where, and optionally how full to charge or how long to stay. */
struct StopEdit: Equatable {
    var chargerId: String
    var targetPct: Int? = nil
    var minutes: Int? = nil
}

struct Stop: Equatable {
    var charger: PlanCharger
    var arrivePct: Double
    var leavePct: Double
    var minutes: Int
    var kwh: Double
    var cost: Double?
    /** The user picked this charger (or changed its numbers). */
    var pinned: Bool
    /** Minutes after departure when the car gets here. */
    var atMin: Double
    var alternatives: [PlanCharger]
}

struct Plan: Equatable {
    var stops: [Stop]
    var arrivePct: Double
    var driveMin: Double
    var chargeMin: Int
    var totalMin: Double
    var totalKm: Double
    /** False when the car can't get there: no charger within reach after `failKm`. */
    var ok: Bool
    var failKm: Double?
    var cost: Double?
    var currency: String
    var unpriced: Int
    /** Battery % at every point of the route (filled in by the Planner). */
    var socAt: [Double] = []
    /** Energy the driving takes (kWh), stops left out. */
    var usedKwh: Double = 0.0
}

struct PlanOptions {
    var startPct: Double
    /** Never plan to go below this. */
    var minPct: Int
    /** Charge to this at a stop, unless less is enough. */
    var targetPct: Int
    var batteryKwh: Double
    var carMaxKw: Double
}

enum TripPlanner {
    /** Road distance to a charger against the straight line, and the minutes to park and plug in. */
    private static let detour = 1.4
    private static let plugMin = 5.0
    /** Energy lost between the charger's meter and the battery. */
    private static let loss = 1.07

    static func plan(_ route: RouteData, _ energy: [Double], _ chargers: [PlanCharger], _ o: PlanOptions,
                     _ edits: [StopEdit], _ excluded: Set<String>, _ model: Consumption.Model, _ preferred: Set<String> = []) -> Plan {
        let n = route.size
        if n < 2 || energy.count != n {
            return Plan(stops: [], arrivePct: o.startPct, driveMin: 0.0, chargeMin: 0, totalMin: 0.0, totalKm: 0.0, ok: true, failKm: nil, cost: nil, currency: "", unpriced: 0)
        }
        let b = max(o.batteryKwh, 5.0)
        let totalKwh = energy[n - 1]
        func detourKm(_ c: PlanCharger) -> Double { c.offKm * detour * 2 }
        func detourKwh(_ c: PlanCharger) -> Double { detourKm(c) * model.at(50.0) / 100.0 }
        func detourMin(_ c: PlanCharger) -> Double { detourKm(c) / 40.0 * 60.0 }
        func effKw(_ c: PlanCharger) -> Double { min(c.kw <= 0 ? 50.0 : c.kw, o.carMaxKw) }
        // Far along the route is good; slow, far off the road or a single plug is not.
        // A charger right by a stop the user chose to pass through is worth a lot: it saves a separate stop.
        func score(_ c: PlanCharger) -> Double {
            c.km - (1 - effKw(c) / o.carMaxKw) * 70 - c.offKm * 12 - (c.points == 1 ? 12 : 0) + (preferred.contains(c.id) ? 80 : 0)
        }
        /** The first of the best: like Kotlin's maxByOrNull. */
        func best(_ list: [PlanCharger]) -> PlanCharger? {
            var out: PlanCharger? = nil
            var top = -Double.greatestFiniteMagnitude
            for c in list { let s = score(c); if out == nil || s > top { out = c; top = s } }
            return out
        }

        var byId: [String: PlanCharger] = [:]
        for c in chargers { byId[c.id] = c }
        let pins: [(PlanCharger, StopEdit)] = stableSorted(edits.compactMap { e in byId[e.chargerId].map { ($0, e) } }) { $0.0.km < $1.0.km }
        let pinnedIds = Set(pins.map { $0.0.id })
        var used = Set<String>()
        var stops: [Stop] = []

        var soc = o.startPct
        var pos = 0
        var clock = 0.0
        var drive = 0.0
        var pin = 0
        var ok = true
        var failKm: Double? = nil
        var guardCount = 0

        while true {
            guardCount += 1
            if guardCount > 41 { ok = false; failKm = route.km[pos]; break }
            let next: (PlanCharger, StopEdit)? = pin < pins.count ? pins[pin] : nil
            let posKwh = energy[pos]
            let posKm = route.km[pos]
            // Already below the minimum (a low start): get to a charger on what is left, down to a small reserve.
            let floor = soc > Double(o.minPct) ? Double(o.minPct) : min(5.0, soc / 2)
            let budget = posKwh + (soc - floor) / 100 * b
            let goalKwh = next.map { energy[$0.0.idx] + detourKwh($0.0) } ?? totalKwh
            let goalKm = next?.0.km ?? route.totalKm
            // The last point the battery reaches: energy can go down again after a climb, so stop at the first point out of reach.
            var reach = pos
            while reach < n - 1 && energy[reach + 1] <= budget + 1e-9 { reach += 1 }
            let within = chargers.filter { $0.km > posKm + 8 && $0.idx <= reach && !excluded.contains($0.id) && !used.contains($0.id) && energy[$0.idx] + detourKwh($0) <= budget + 1e-9 }

            let c: PlanCharger
            let edit: StopEdit?
            if goalKwh <= budget + 1e-9 && (next?.0.idx ?? (n - 1)) <= reach {
                guard let nx = next else { break }            // the destination is within reach
                c = nx.0; edit = nx.1; pin += 1
            } else {
                let cands = within.filter { !pinnedIds.contains($0.id) && $0.km < goalKm - 5 }
                guard let top = best(cands) else {
                    ok = false
                    var i = pos
                    while i < n - 1 && energy[i + 1] <= budget { i += 1 }
                    failKm = route.km[i]
                    break
                }
                // A charger by a stop on the way is the natural place to charge: it saves a separate stop,
                // as long as it isn't far short of the best charger within reach.
                if let pref = best(cands.filter { preferred.contains($0.id) }), pref.km >= top.km - 80 { c = pref } else { c = top }
                edit = nil
            }

            let arr = min(max(soc - (energy[c.idx] + detourKwh(c) - posKwh) / b * 100, 0.0), 100.0)
            // What the next leg needs: to the next chosen stop, or to the destination, with the minimum left.
            let after: (PlanCharger, StopEdit)? = pin < pins.count ? pins[pin] : nil
            let nextKwh = after.map { energy[$0.0.idx] + detourKwh($0.0) } ?? totalKwh
            let needPct = Double(o.minPct) + (nextKwh - energy[c.idx]) / b * 100 + 2
            // "Charge to" is a ceiling: never fill above it (a stop the user set to a higher number may go there).
            // A longer break only keeps the car plugged in longer; it doesn't raise the charge past the ceiling.
            let cap = Double(edit?.targetPct ?? o.targetPct)
            var leave: Double
            if let m = edit?.minutes { leave = min(ChargeCurve.pctAfter(arr, Double(m), b, effKw(c), o.carMaxKw), cap) }
            else if let t = edit?.targetPct { leave = Double(t) }
            else { leave = min(needPct, cap) }
            leave = min(max(leave, arr), 100.0)
            let mins = edit?.minutes.map { Double($0) } ?? ChargeCurve.minutes(arr, leave, b, effKw(c), o.carMaxKw)
            let kwh = (leave - arr) / 100 * b
            let leg = route.min[c.idx] - route.min[pos] + detourMin(c)
            clock += leg; drive += leg
            let alternatives = Array(stableSorted(within.filter { $0.id != c.id && !pinnedIds.contains($0.id) && $0.km < goalKm + 0.001 }) { score($0) > score($1) }.prefix(6))
            stops.append(Stop(charger: c, arrivePct: arr, leavePct: leave, minutes: Int((mins + 0.5).rounded(.down)), kwh: kwh,
                              cost: c.price.map { $0 * kwh * loss }, pinned: edit != nil, atMin: clock, alternatives: alternatives))
            used.insert(c.id)
            if kwh > 0.01 { clock += mins + plugMin }
            soc = leave
            pos = c.idx
        }

        let last = route.totalMin - route.min[pos]
        clock += last; drive += last
        let arrive = min(soc - (totalKwh - energy[pos]) / b * 100, 100.0)
        let charging = stops.filter { $0.kwh > 0.01 }
        let cur = charging.first { $0.cost != nil }?.charger.currency ?? ""
        let priced = charging.filter { $0.cost != nil && $0.charger.currency == cur }
        return Plan(
            stops: stops, arrivePct: arrive, driveMin: drive, chargeMin: stops.reduce(0) { $0 + $1.minutes }, totalMin: clock,
            totalKm: route.totalKm + stops.reduce(0.0) { $0 + detourKm($1.charger) }, ok: ok, failKm: failKm,
            cost: priced.isEmpty ? nil : priced.reduce(0.0) { $0 + ($1.cost ?? 0) }, currency: cur, unpriced: charging.count - priced.count
        )
    }
}

/// Runs `op`, but gives up (nil) after `ms` milliseconds. Errors also give nil; being cancelled from outside
/// cancels `op` too.
func withTimeoutOrNil<T: Sendable>(_ ms: UInt64, _ op: @escaping @Sendable () async throws -> T?) async -> T? {
    await withTaskGroup(of: T?.self) { group -> T? in
        group.addTask { try? await op() }
        group.addTask { try? await Task.sleep(nanoseconds: ms * 1_000_000); return nil }
        let first = await group.next() ?? nil
        group.cancelAll()
        return first
    }
}

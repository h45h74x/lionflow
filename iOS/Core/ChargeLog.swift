import Foundation

/** One report during a charging session: when, the battery level, and the charging power the car reported (if any). */
struct ChargePoint: Equatable {
    var t: Int64
    var pct: Double
    var kw: Double?
}

/** A place where you charge: Home or one of up to 5 known chargers. Price per kWh (0 = free). */
struct ChargePlace: Equatable {
    var id: String          // "home" or "k1".."k5"
    var name: String
    var address: String
    var lat: Double?
    var lon: Double?
    var price: Double       // per kWh, 0 = free
    /** A cheaper price per kWh in some hours of the day (a night rate), or nil when the price is the same all day. */
    var offPrice: Double? = nil
    /** The cheaper hours: from and to, in minutes after midnight (may go past midnight: 23:00 to 06:00). */
    var offFrom = 23 * 60
    var offTo = 6 * 60

    func toJson() -> JSONObject {
        let j = JSONObject()
        j.put("id", id)
        j.put("name", name)
        j.put("address", address)
        j.put("lat", lat.map { JSONValue.double($0) } ?? JSONValue.null)
        j.put("lon", lon.map { JSONValue.double($0) } ?? JSONValue.null)
        j.put("price", price)
        if let off = offPrice {
            j.put("offPrice", off)
            j.put("offFrom", offFrom)
            j.put("offTo", offTo)
        }
        return j
    }

    /// The price per kWh of a session from `start` to `end`: with cheaper hours, the two prices mixed by how much of
    /// the session fell in them (the car is taken to charge at an even pace).
    func priceFor(_ start: Int64, _ end: Int64) -> Double {
        guard let off = offPrice else { return price }
        let share = ChargeLog.offPeakShare(start, end, offFrom, offTo)
        return share * off + (1 - share) * price
    }

    static func fromJson(_ j: JSONObject) -> ChargePlace {
        ChargePlace(id: j.optString("id"), name: j.optString("name"), address: j.optString("address"),
                    lat: j.isNull("lat") ? nil : j.optDouble("lat"), lon: j.isNull("lon") ? nil : j.optDouble("lon"),
                    price: j.optDouble("price", 0.0),
                    offPrice: j.has("offPrice") && !j.isNull("offPrice") ? j.num("offPrice") : nil,
                    offFrom: j.optInt("offFrom", 23 * 60), offTo: j.optInt("offTo", 6 * 60))
    }
}

struct PlacesConfig: Equatable {
    var home: ChargePlace? = nil
    var known: [ChargePlace] = []       // up to 5
    var publicAcPrice = 0.0             // estimate for unknown AC chargers, 0 = don't estimate
    var publicDcPrice = 0.0             // estimate for unknown fast chargers
    var currency = "kr"
}

/** One charging session, built from the car's own status reports. */
struct ChargeSession: Equatable, Identifiable {
    var id: Int64
    var start: Int64
    var end: Int64
    var startPct: Double
    var endPct: Double
    var kwh: Double
    var peakKw: Double?
    var mode: String?        // Slow (AC) | Quick (DC)
    var lat: Double?
    var lon: Double?
    var address: String?     // looked up from the car's position
    var source: String?      // charger name/operator if a known public charger is right there
    /** True when `kwh` comes from the energy the car reported in the battery (not from % × battery size). */
    var measured = false
    /** Where it was, set by hand: "home", a known charger's id ("k1" …) or "public". Nil: from the car's position. */
    var placeId: String? = nil
    /** The price per kWh, set by hand (a total cost is kept as total ÷ kWh). Nil: the place's price. */
    var price: Double? = nil
    /** The car's reports during the session, oldest first: the charging curve. Empty for sessions from before it was kept. */
    var points: [ChargePoint] = []

    var hours: Double { Double(end - start) / 3_600_000.0 }
    var avgKw: Double? { hours > 0.05 ? kwh / hours : nil }

    private static func orNull(_ d: Double?) -> JSONValue { d.map { JSONValue.double($0) } ?? JSONValue.null }
    private static func orNull(_ s: String?) -> JSONValue { s.map { JSONValue.string($0) } ?? JSONValue.null }

    func toJson() -> JSONObject {
        let j = JSONObject()
        j.put("id", id)
        j.put("start", start)
        j.put("end", end)
        j.put("startPct", startPct)
        j.put("endPct", endPct)
        j.put("kwh", kwh)
        j.put("peakKw", ChargeSession.orNull(peakKw))
        j.put("mode", ChargeSession.orNull(mode))
        j.put("lat", ChargeSession.orNull(lat))
        j.put("lon", ChargeSession.orNull(lon))
        j.put("address", ChargeSession.orNull(address))
        j.put("source", ChargeSession.orNull(source))
        j.put("measured", measured)
        if let p = placeId { j.put("place", p) }
        if let p = price { j.put("price", p) }
        if !points.isEmpty { j.put("pts", ChargeLog.pointsToJson(points, start)) }
        return j
    }

    static func fromJson(_ j: JSONObject) -> ChargeSession? {
        guard j.has("id"), j.has("start"), j.has("end"), let startPct = j.num("startPct"), let endPct = j.num("endPct"), let kwh = j.num("kwh") else { return nil }
        return ChargeSession(
            id: j.optLong("id"), start: j.optLong("start"), end: j.optLong("end"), startPct: startPct, endPct: endPct, kwh: kwh,
            peakKw: j.isNull("peakKw") ? nil : j.optDouble("peakKw"),
            mode: j.isNull("mode") ? nil : j.optString("mode"),
            lat: j.isNull("lat") ? nil : j.optDouble("lat"), lon: j.isNull("lon") ? nil : j.optDouble("lon"),
            address: j.isNull("address") ? nil : j.optString("address"), source: j.isNull("source") ? nil : j.optString("source"),
            measured: j.optBoolean("measured", false),
            placeId: j.optString("place").isEmpty ? nil : j.optString("place"),
            price: j.has("price") && !j.isNull("price") ? j.num("price") : nil,
            points: ChargeLog.pointsFromJson(j.optJSONArray("pts"), j.optLong("start")))
    }

    /// Battery health worked out from charging sessions: how many kWh went into the battery per 100 %, compared
    /// with the battery's size when new (`newKwh`). Uses sessions where the car reported the energy in the battery
    /// and the level rose by at least 15 %; needs 3 of them. Returns (health %, sessions used), or nil.
    /// Not an official number: it depends on how exactly the car reports energy and level.
    static func healthEstimate(_ sessions: [ChargeSession], _ newKwh: Double?) -> (Double, Int)? {
        guard let new = newKwh, new >= 5 else { return nil }
        // The 20 newest usable sessions, so the figure follows the battery as it ages.
        let usable = stableSorted(sessions.filter { $0.measured && $0.endPct - $0.startPct >= 15 && $0.kwh > 0 }) { $0.start > $1.start }
        let caps = Array(usable.map { $0.kwh / (($0.endPct - $0.startPct) / 100.0) }.filter { $0 >= new * 0.5 && $0 <= new * 1.15 }.prefix(20))
        if caps.count < 3 { return nil }
        let sorted = caps.sorted()
        let median = sorted.count % 2 == 1 ? sorted[sorted.count / 2] : (sorted[sorted.count / 2 - 1] + sorted[sorted.count / 2]) / 2
        return (min(median / new * 100, 100.0), caps.count)
    }
}

/** Where a session happened and what it cost. `kind`: home | known | public | unknown. */
struct PlaceMatch: Equatable {
    var kind: String
    var label: String
    var price: Double?
}

/// Charging log. The car has no charging history, so LionFlow watches its status reports and turns
/// "charging started → stopped" into sessions. Everything stays on the phone.
enum ChargeLog {
    /// The currencies to pick from for charging and fuel prices.
    static let currencies = ["€", "kr", "£", "$", "CHF", "zł", "Kč", "Ft", "lei"]

    private static let lock = NSRecursiveLock()
    private static var prefs: KeyValueStore?
    private static var vin = ""
    private static var realPrefs: KeyValueStore?
    private static var realVin = ""

    private(set) static var sessions: [ChargeSession] = []
    /** The session in progress (end = last report so far). */
    private(set) static var active: ChargeSession?
    private(set) static var places = PlacesConfig()

    /** Told (on any thread) when the sessions, the session in progress or the places changed. */
    static var onChange: (() -> Void)?
    /** The chargers last saved for the map (JSON text), to name a public charger a session happened at. */
    static var savedChargers: () -> String? = { nil }
    /** Looks up a street address for a position. The app plugs in the network call; tests leave it out. */
    static var addressLookup: ((Double, Double) async -> String?)?
    static var clock: () -> Int64 = { nowMillis() }

    private static func k(_ name: String) -> String { vin.isEmpty ? name : "\(name)_\(vin)" }
    private static func changed() { onChange?() }

    static func start(_ store: KeyValueStore, _ currentVin: String?) {
        lock.lock()
        prefs = store
        vin = currentVin ?? ""
        sessions = loadSessions()
        active = loadActive().flatMap { activeToSession($0) }
        places = loadPlaces()
        lock.unlock()
        changed()
        fillAddresses()
    }

    /** Demo mode: use a separate, throw-away store filled with sample data. The real log is untouched. */
    static func enterDemo(_ demoStore: KeyValueStore, _ demoVin: String, _ list: [ChargeSession], _ cfg: PlacesConfig) {
        lock.lock()
        if realPrefs == nil {
            realPrefs = prefs
            realVin = vin
        }
        demoStore.removeAll()
        prefs = demoStore
        vin = demoVin
        active = nil
        lock.unlock()
        save(list)
        savePlaces(cfg)
    }

    static func exitDemo() {
        lock.lock()
        guard let p = realPrefs else { lock.unlock(); return }
        prefs = p
        vin = realVin
        realPrefs = nil
        sessions = loadSessions()
        active = loadActive().flatMap { activeToSession($0) }
        places = loadPlaces()
        lock.unlock()
        changed()
    }

    /** Reads the log and the places again from the store (after a backup was put back). */
    static func reload() {
        lock.lock()
        sessions = loadSessions()
        active = loadActive().flatMap { activeToSession($0) }
        places = loadPlaces()
        lock.unlock()
        changed()
    }

    /** Show another car's log. */
    static func setVin(_ v: String) {
        lock.lock()
        vin = v
        sessions = loadSessions()
        active = loadActive().flatMap { activeToSession($0) }
        lock.unlock()
        changed()
    }

    private static func fillAddresses() {
        // Fill in any addresses that couldn't be looked up earlier (offline).
        for s in sessions.filter({ $0.address == nil && $0.lat != nil }).prefix(3) { lookupAddress(s.id) }
    }

    // MARK: Session detection

    static func observe(_ st: VehicleStatus) {
        lock.lock()
        defer { lock.unlock() }
        guard let p = prefs, let pct = st.batteryPct else { return }
        let t = st.energyAtMillis ?? st.updatedAtMillis ?? clock()
        var a = loadActive()

        // A session left open for over a day (phone off, car asleep) is closed first.
        if let open = a, t - open.optLong("lastT") > 24 * 3_600_000 {
            finish(open, nil, nil, nil)
            a = nil
        }

        if st.isCharging {
            var kw: Double? = nil
            if let r = ChargePower.reading(st), r.measured { kw = r.kw }
            let cur: JSONObject
            if let open = a {
                cur = open
                if cur.isNull("lat"), let lat = st.lat {
                    cur.put("lat", lat)
                    cur.put("lon", orNull(st.lon))
                }
                if let kw = kw, cur.isNull("peak") || kw > cur.optDouble("peak") { cur.put("peak", kw) }
                if st.chargingMode == "Quick" { cur.put("mode", "Quick") }
                cur.put("usable", ChargePower.usableKwh(st))   // a corrected battery size applies to a session already running
            } else {
                cur = JSONObject()
                cur.put("start", t)
                cur.put("startPct", pct)
                cur.put("startKwh", orNull(st.residualKwh))
                // Plugged in earlier at a lower level and the charge already ran unseen (a timer): start from there.
                if let m = pluggedMark(st, t), pct >= m.optDouble("startPct") + 1 {
                    cur.put("start", m.optLong("start"))
                    cur.put("startPct", m.optDouble("startPct"))
                    cur.put("startKwh", m.isNull("startKwh") ? JSONValue.null : JSONValue.double(m.optDouble("startKwh")))
                }
                cur.put("lat", orNull(st.lat))
                cur.put("lon", orNull(st.lon))
                cur.put("mode", st.chargingMode.map { JSONValue.string($0) } ?? JSONValue.null)
                cur.put("peak", orNull(kw))
                cur.put("usable", ChargePower.usableKwh(st))
            }
            p.set(k("plugged"), nil)
            if t > cur.optLong("lastT", 0) || !cur.has("pts") { addPoint(cur, t, pct, kw) }
            if t >= cur.optLong("lastT", 0) {
                cur.put("lastT", t)
                cur.put("lastPct", pct)
                cur.put("lastKwh", orNull(st.residualKwh))
            }
            p.set(k("active"), cur.toString())
            active = activeToSession(cur)
            changed()
        } else if let open = a {
            // A "Failure" report while still plugged in is often a short hiccup: the car goes on charging and the
            // next report says so. The session stays open, so one charge isn't split in two; unplugging, a finished
            // or stopped charge, or a day without charging still closes it.
            if st.plugged && st.chargingStatus == "Failure" { return }
            // Charging stopped. If this report shows a higher level (finished while we weren't looking), use it.
            let higher = pct > open.optDouble("lastPct") && t > open.optLong("lastT")
            finish(open, higher ? pct : nil, higher ? t : nil, higher ? st.residualKwh : nil)
            p.set(k("plugged"), nil)
            if st.plugged && st.chargingStatus != "Finished" { markPlugged(p, st, pct, t) }
        } else {
            // Not charging and no session open. A car charging on a timer (at night) is often only seen plugged in
            // and waiting, then finished (or unplugged) at a higher level the next morning: that charge is logged
            // from the plugged-in report to this one.
            let m = pluggedMark(st, t)
            if let m = m, pct >= m.optDouble("startPct") + 1, !st.plugged || st.chargingStatus == "Finished" {
                let a = JSONObject()
                a.put("start", m.optLong("start"))
                a.put("startPct", m.optDouble("startPct"))
                a.put("startKwh", m.isNull("startKwh") ? JSONValue.null : JSONValue.double(m.optDouble("startKwh")))
                a.put("lat", m.isNull("lat") ? orNull(st.lat) : JSONValue.double(m.optDouble("lat")))
                a.put("lon", m.isNull("lon") ? orNull(st.lon) : JSONValue.double(m.optDouble("lon")))
                a.put("mode", JSONValue.null)
                a.put("peak", JSONValue.null)
                a.put("usable", ChargePower.usableKwh(st))
                a.put("lastT", t)
                a.put("lastPct", pct)
                a.put("lastKwh", orNull(st.residualKwh))
                p.set(k("plugged"), nil)
                finish(a, nil, nil, nil)
            } else if !st.plugged {
                p.set(k("plugged"), nil)
            } else if m.map({ pct < $0.optDouble("startPct") }) ?? true {
                markPlugged(p, st, pct, t)
            }
        }
    }

    /** Remembers a report of the car plugged in but not charging, the start of a charge LionFlow may not see run. */
    private static func markPlugged(_ p: KeyValueStore, _ st: VehicleStatus, _ pct: Double, _ t: Int64) {
        let m = JSONObject()
        m.put("start", t)
        m.put("startPct", pct)
        m.put("startKwh", orNull(st.residualKwh))
        m.put("lat", orNull(st.lat))
        m.put("lon", orNull(st.lon))
        p.set(k("plugged"), m.toString())
    }

    /** The plugged-in report remembered, when it is from the last day and from where the car is now. */
    private static func pluggedMark(_ st: VehicleStatus, _ t: Int64) -> JSONObject? {
        guard let text = prefs?.string(k("plugged")), let m = try? JSONObject(text) else { return nil }
        let age = t - m.optLong("start")
        if age <= 0 || age > 24 * 3_600_000 { return nil }
        if let la = st.lat, let lo = st.lon, !m.isNull("lat"), !m.isNull("lon"),
           distanceM(la, lo, m.optDouble("lat"), m.optDouble("lon")) > 200 { return nil }
        return m
    }

    private static func orNull(_ d: Double?) -> JSONValue { d.map { JSONValue.double($0) } ?? JSONValue.null }

    /// Most points kept for a running session; a finished one keeps at most `keepPoints` (the log holds up to 500).
    private static let maxPoints = 240
    static let keepPoints = 48

    /** Adds a report to the running session's curve ("pts": [time, %, kW or null]). */
    private static func addPoint(_ a: JSONObject, _ t: Int64, _ pct: Double, _ kw: Double?) {
        let pts = a.optJSONArray("pts") ?? JSONArray()
        pts.put(JSONArray().put(t).put(pct).put(orNull(kw)))
        // A very long session: keep every second point (the first and the newest stay).
        if pts.length() > maxPoints {
            let thin = JSONArray()
            for i in 0..<pts.length() where i % 2 == 0 || i == pts.length() - 1 {
                if let v = pts.opt(i) { thin.put(v) }
            }
            a.put("pts", thin)
        } else {
            a.put("pts", pts)
        }
    }

    private static func activePoints(_ a: JSONObject) -> [ChargePoint] {
        guard let pts = a.optJSONArray("pts") else { return [] }
        return (0..<pts.length()).compactMap { i -> ChargePoint? in
            guard let e = pts.optJSONArray(i) else { return nil }
            let kw = e.isNull(2) ? nil : e.optDouble(2)
            return ChargePoint(t: e.optLong(0), pct: e.optDouble(1), kw: kw.flatMap { $0.isNaN ? nil : $0 })
        }
    }

    /// At most `max` points, spread evenly over the session; the first and the last always stay.
    static func thinPoints(_ points: [ChargePoint], _ max: Int = keepPoints) -> [ChargePoint] {
        if points.count <= max || max < 2 { return points }
        let step = Double(points.count - 1) / Double(max - 1)
        var out: [ChargePoint] = []
        for i in 0..<max {
            let p = points[min(Swift.max(Int((Double(i) * step).rounded()), 0), points.count - 1)]
            if !out.contains(p) { out.append(p) }
        }
        return out
    }

    private static func round1(_ v: Double) -> Double { (v * 10).rounded() / 10 }

    /** A session's curve as kept with it: [minutes after the start, %, kW or null]. */
    static func pointsToJson(_ points: [ChargePoint], _ start: Int64) -> JSONArray {
        let out = JSONArray()
        for pt in points {
            out.put(JSONArray().put(round1(Double(pt.t - start) / 60_000.0)).put(round1(pt.pct)).put(orNull(pt.kw.map { round1($0) })))
        }
        return out
    }

    static func pointsFromJson(_ arr: JSONArray?, _ start: Int64) -> [ChargePoint] {
        guard let arr = arr else { return [] }
        return (0..<arr.length()).compactMap { i -> ChargePoint? in
            guard let e = arr.optJSONArray(i) else { return nil }
            let minutes = e.optDouble(0), pct = e.optDouble(1)
            if minutes.isNaN || pct.isNaN { return nil }
            let kw = e.isNull(2) ? nil : e.optDouble(2)
            return ChargePoint(t: start + Int64((minutes * 60_000).rounded()), pct: pct, kw: kw.flatMap { $0.isNaN ? nil : $0 })
        }
    }

    private static func finish(_ a: JSONObject, _ endPct: Double?, _ endT: Int64?, _ endKwh: Double?) {
        guard let p = prefs else { return }
        p.set(k("active"), nil)
        active = nil
        defer { changed() }
        guard var s = activeToSession(a, endPct, endT, endKwh) else { return }
        s.points = thinPoints(s.points)
        if s.kwh < 0.3 || (s.end - s.start < 2 * 60_000 && s.endPct - s.startPct < 1) { return }
        save(Array(([s] + loadSessions()).prefix(500)))
        lookupAddress(s.id)
    }

    private static func activeToSession(_ a: JSONObject, _ endPct: Double? = nil, _ endT: Int64? = nil, _ endKwh: Double? = nil) -> ChargeSession? {
        guard a.has("start"), let startPct = a.num("startPct") else { return nil }
        let lastPct = endPct ?? a.optDouble("lastPct", startPct)
        let startKwh: Double? = a.isNull("startKwh") ? nil : a.optDouble("startKwh")
        let lastKwh: Double? = endKwh ?? (a.isNull("lastKwh") ? nil : a.optDouble("lastKwh"))
        let usable = a.optDouble("usable", 73.0)
        var measured = false
        var kwh = max((lastPct - startPct) / 100.0 * usable, 0.0)
        if let s = startKwh, let l = lastKwh, l > s {
            kwh = l - s
            measured = true
        }
        let lat: Double? = a.isNull("lat") ? nil : a.optDouble("lat")
        let lon: Double? = a.isNull("lon") ? nil : a.optDouble("lon")
        var near: String? = nil
        if let la = lat, let lo = lon { near = nearbyCharger(la, lo) }
        let start = a.optLong("start")
        return ChargeSession(
            id: start, start: start, end: endT ?? a.optLong("lastT", start),
            startPct: startPct, endPct: lastPct, kwh: kwh,
            peakKw: a.isNull("peak") ? nil : a.optDouble("peak"),
            mode: a.isNull("mode") ? nil : a.optString("mode"),
            lat: lat, lon: lon, address: nil, source: near, measured: measured,
            points: {
                let pts = activePoints(a)
                // Finished at a higher level than last seen: that report ends the curve.
                if let ep = endPct, let et = endT, let last = pts.last, et > last.t { return pts + [ChargePoint(t: et, pct: ep, kw: nil)] }
                return pts
            }())
    }

    // MARK: Places

    static func match(_ s: ChargeSession, _ cfg: PlacesConfig? = nil) -> PlaceMatch {
        let cfg = cfg ?? places
        var m = place(s, cfg)
        // A price set by hand on the session wins over the place's.
        if let p = s.price { m.price = p }
        return m
    }

    private static func place(_ s: ChargeSession, _ cfg: PlacesConfig) -> PlaceMatch {
        // Set by hand on the session: Home, one of the known chargers, or "somewhere else".
        if let id = s.placeId {
            if id == "home", let h = cfg.home { return PlaceMatch(kind: "home", label: "Home", price: h.priceFor(s.start, s.end)) }
            if id == "public" { return away(s, cfg) }
            if let kn = cfg.known.first(where: { $0.id == id }) {
                return PlaceMatch(kind: "known", label: kn.name.allSatisfy({ $0.isWhitespace }) ? "Known charger" : kn.name, price: kn.priceFor(s.start, s.end))
            }
        }
        if let lat = s.lat, let lon = s.lon {
            if let h = cfg.home, let hla = h.lat, let hlo = h.lon, distanceM(lat, lon, hla, hlo) <= 50 { return PlaceMatch(kind: "home", label: "Home", price: h.priceFor(s.start, s.end)) }
            for kn in cfg.known {
                if let kla = kn.lat, let klo = kn.lon, distanceM(lat, lon, kla, klo) <= 75 {
                    return PlaceMatch(kind: "known", label: kn.name.allSatisfy({ $0.isWhitespace }) ? "Known charger" : kn.name, price: kn.priceFor(s.start, s.end))
                }
            }
        }
        return away(s, cfg)
    }

    /** Not at home or a known charger: the public price estimate, if one is set. */
    private static func away(_ s: ChargeSession, _ cfg: PlacesConfig) -> PlaceMatch {
        let dc = s.mode == "Quick"
        let estimate = dc ? cfg.publicDcPrice : cfg.publicAcPrice
        let label = s.source ?? s.address ?? (s.lat == nil ? "Unknown place" : "Away")
        return PlaceMatch(kind: s.lat == nil ? "unknown" : "public", label: label, price: estimate > 0 ? estimate : nil)
    }

    /// How much of `start`..`end` falls in the daily hours `fromMin`..`toMin` (minutes after midnight, the phone's
    /// time; the hours may go past midnight), from 0 to 1. Looked at in 5-minute steps.
    static func offPeakShare(_ start: Int64, _ end: Int64, _ fromMin: Int, _ toMin: Int, _ zone: TimeZone = .current) -> Double {
        if fromMin == toMin { return 0 }
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = zone
        func inside(_ t: Int64) -> Bool {
            let p = cal.dateComponents([.hour, .minute], from: Date(timeIntervalSince1970: Double(t) / 1000))
            let m = (p.hour ?? 0) * 60 + (p.minute ?? 0)
            return fromMin < toMin ? (m >= fromMin && m < toMin) : (m >= fromMin || m < toMin)
        }
        if end <= start { return inside(start) ? 1 : 0 }
        let step = max(Int64(5 * 60_000), (end - start) / 5000)
        var n = 0
        var hit = 0
        var t = start + step / 2
        while t < end {
            n += 1
            if inside(t) { hit += 1 }
            t += step
        }
        if n == 0 { return inside(start + (end - start) / 2) ? 1 : 0 }
        return Double(hit) / Double(n)
    }

    /** Sets where a session was and its price by hand (`placeId` or `price` nil: worked out as usual). */
    static func edit(_ id: Int64, placeId: String?, price: Double?) {
        save(loadSessions().map { s in
            guard s.id == id else { return s }
            var e = s
            e.placeId = placeId
            e.price = price
            return e
        })
    }

    static func savePlaces(_ cfg: PlacesConfig) {
        lock.lock()
        places = cfg
        let known = JSONArray()
        for kn in cfg.known { known.put(kn.toJson()) }
        let j = JSONObject()
        j.put("home", cfg.home.map { JSONValue.object($0.toJson()) } ?? JSONValue.null)
        j.put("known", known)
        j.put("publicAc", cfg.publicAcPrice)
        j.put("publicDc", cfg.publicDcPrice)
        j.put("currency", cfg.currency)
        prefs?.set("places", j.toString())
        lock.unlock()
        changed()
    }

    private static func loadPlaces() -> PlacesConfig {
        guard let text = prefs?.string("places"), let j = try? JSONObject(text) else { return PlacesConfig() }
        return PlacesConfig(
            home: j.optJSONObject("home").map { ChargePlace.fromJson($0) },
            known: (j.optJSONArray("known")?.objects() ?? []).map { ChargePlace.fromJson($0) },
            publicAcPrice: j.optDouble("publicAc", 0.0), publicDcPrice: j.optDouble("publicDc", 0.0),
            currency: j.optString("currency", "kr"))
    }

    // MARK: Storage

    // ---------------- battery health estimate ----------------

    /// The sessions the health estimate is worked out from: those after the last reset. Changing the battery size
    /// (in Settings, or what the car reports) resets it by itself, since older sessions were counted with the old size.
    static func healthSessions(_ newKwh: Double?) -> [ChargeSession] {
        guard let p = prefs, let kwh = newKwh else { return sessions }
        let was = Double(p.string(k("healthKwh")) ?? "") ?? 0
        if was == 0 { p.set(k("healthKwh"), String(kwh)) }
        else if abs(was - kwh) > 0.5 { p.set(k("healthKwh"), String(kwh)); p.set(k("healthFrom"), String(clock())) }
        let from = Int64(p.string(k("healthFrom")) ?? "") ?? 0
        return sessions.filter { $0.start >= from }
    }

    /// Starts the health estimate over from the next charging sessions.
    static func resetHealth() {
        prefs?.set(k("healthFrom"), String(clock()))
        changed()
    }

    private static func loadSessions() -> [ChargeSession] {
        guard let a = try? JSONArray(prefs?.string(k("sessions")) ?? "[]") else { return [] }
        return a.objects().compactMap { ChargeSession.fromJson($0) }
    }

    private static func loadActive() -> JSONObject? {
        guard let text = prefs?.string(k("active")) else { return nil }
        return try? JSONObject(text)
    }

    private static func save(_ list: [ChargeSession]) {
        lock.lock()
        sessions = list
        let a = JSONArray()
        for s in list { a.put(s.toJson()) }
        prefs?.set(k("sessions"), a.toString())
        lock.unlock()
        changed()
    }

    static func delete(_ id: Int64) { save(loadSessions().filter { $0.id != id }) }

    static func clearAll() {
        lock.lock()
        prefs?.set(k("sessions"), nil)
        prefs?.set(k("active"), nil)
        sessions = []
        active = nil
        lock.unlock()
        changed()
    }

    // MARK: Addresses

    private static func lookupAddress(_ id: Int64) {
        guard let lookup = addressLookup, let s = sessions.first(where: { $0.id == id }), let lat = s.lat, let lon = s.lon else { return }
        Task.detached {
            guard let addr = await lookup(lat, lon) else { return }
            save(loadSessions().map { one in
                var copy = one
                if copy.id == id { copy.address = addr }
                return copy
            })
        }
    }

    /** Name of a public charger within 120 m, from the chargers LionFlow already loaded for the map. */
    private static func nearbyCharger(_ lat: Double, _ lon: Double) -> String? {
        guard let text = savedChargers(), let j = try? JSONObject(text), let items = j.optJSONArray("items") else { return nil }
        var best: (Double, String)? = nil
        for c in items.objects() {
            let d = distanceM(lat, lon, c.optDouble("lat"), c.optDouble("lon"))
            if d <= 120 && (best == nil || d < best!.0) { best = (d, c.optString("name")) }
        }
        guard let name = best?.1, !name.allSatisfy({ $0.isWhitespace }) else { return nil }
        return name
    }

    static func distanceM(_ la1: Double, _ lo1: Double, _ la2: Double, _ lo2: Double) -> Double {
        let r = 6_371_000.0
        func rad(_ d: Double) -> Double { d * 0.017453292519943295 }   // Java's Math.toRadians
        let dLa = rad(la2 - la1)
        let dLo = rad(lo2 - lo1)
        let a = sin(dLa / 2)
        let b = sin(dLo / 2)
        let h = a * a + cos(rad(la1)) * cos(rad(la2)) * b * b
        return 2 * r * asin(sqrt(h))
    }
}

import Foundation

// Hills, wind and temperature along a route, and saved plans: a port of the Android app's plan/Conditions.kt and
// plan/PlanStore.kt.

/** The weather at one place along the route, at the time the car gets there. */
struct WeatherSample { var km: Double; var tempC: Double; var windMs: Double; var windFromDeg: Double }

/// What the road and the weather do to the battery, for every stretch of a route: a factor for the cold (or heat),
/// and extra kWh for hills and wind.
final class Conditions: Sendable {
    /** For the stretch before each route point: factor on the normal use. */
    let tempMul: [Double]
    /** For the stretch before each route point: extra kWh (hills, wind); can be negative downhill or with a tailwind. */
    let extraKwh: [Double]
    let climbM: Double
    let descentM: Double
    let tMin: Double?
    let tMax: Double?
    let windMax: Double?

    init(_ tempMul: [Double], _ extraKwh: [Double], _ climbM: Double, _ descentM: Double, _ tMin: Double?, _ tMax: Double?, _ windMax: Double?) {
        self.tempMul = tempMul
        self.extraKwh = extraKwh
        self.climbM = climbM
        self.descentM = descentM
        self.tMin = tMin
        self.tMax = tMax
        self.windMax = windMax
    }

    var hasHills: Bool { climbM > 0 || descentM > 0 }
    var hasWeather: Bool { tMin != nil }
}

enum ConditionsModel {
    /** kWh per metre climbed (2.2 t car, drivetrain losses) and recovered per metre descended (regeneration). */
    static let up = 0.0067
    static let down = 0.0044
    /// The car's own trips already contain an average amount of hills. Take that average off per km, so only what
    /// is steeper or flatter than usual, and the net climb or descent, is added.
    static let usualPerKm = 0.0136
    private static let cdA = 0.7          // drag area of a large family SUV, m²
    private static let driveEff = 0.9

    /** Cold costs range (heating, battery chemistry) and so does heat (air conditioning). */
    static func tempMul(_ t: Double) -> Double {
        if t < 15.0 { return 1.0 + min(0.013 * (15.0 - t), 0.45) }
        if t > 24.0 { return 1.0 + min(0.008 * (t - 24.0), 0.15) }
        return 1.0
    }

    /** Direction of travel in degrees (0 = north) between two points. */
    static func bearing(_ la1: Double, _ lo1: Double, _ la2: Double, _ lo2: Double) -> Double {
        let dy = la2 - la1
        let dx = (lo2 - lo1) * cos((la1 + la2) / 2 * Double.pi / 180)
        return (atan2(dx, dy) * 180 / Double.pi + 360.0).truncatingRemainder(dividingBy: 360.0)
    }

    /// kWh per km extra for driving at `speedKmh` into a head wind of `headMs` (negative = tail wind).
    /// Wind near the road is weaker than the 10 m forecast: counted at 60 %.
    static func windKwhPerKm(_ speedKmh: Double, _ headMs: Double) -> Double {
        let v = speedKmh / 3.6
        let w = headMs * 0.6
        let rel = v + w
        let force = 0.5 * 1.25 * cdA * (rel * abs(rel) - v * v)      // newtons
        return force * 1000.0 / 3.6e6 / driveEff
    }

    /// - elevKm: distance along the route of each height sample
    /// - elev: the heights (m); either may be nil
    static func build(_ r: RouteData, _ elevKm: [Double]?, _ elev: [Double]?, _ weather: [WeatherSample]) -> Conditions? {
        let n = r.size
        if n < 2 { return nil }
        let hills = elevKm != nil && elev != nil && elev!.count >= 2 && elevKm!.count == elev!.count
        if !hills && weather.isEmpty { return nil }
        var tm = [Double](repeating: 1.0, count: n)
        var extra = [Double](repeating: 0.0, count: n)
        var climb = 0.0
        var desc = 0.0
        var k = 0
        let ws = stableSorted(weather) { $0.km < $1.km }
        for i in 1..<n {
            let dk = r.km[i] - r.km[i - 1]
            if dk <= 0 { continue }
            let mid = (r.km[i] + r.km[i - 1]) / 2
            if hills, let ek = elevKm, let ev = elev {
                while k < ek.count - 2 && ek[k + 1] <= mid { k += 1 }
                let len = max(ek[k + 1] - ek[k], 0.1)
                let dh = ev[k + 1] - ev[k]
                let frac = min(dk / len, 1.0)
                extra[i] += (dh > 0 ? dh * up : dh * down) * frac - usualPerKm * dk
                if dh > 0 { climb += dh * frac } else { desc -= dh * frac }
            }
            if !ws.isEmpty {
                var w = ws[0]
                var best = abs(w.km - mid)
                for s in ws { let d = abs(s.km - mid); if d < best { best = d; w = s } }
                tm[i] = tempMul(w.tempC)
                let heading = bearing(r.lat[i - 1], r.lon[i - 1], r.lat[i], r.lon[i])
                let head = w.windMs * cos((w.windFromDeg - heading) * Double.pi / 180)
                extra[i] += windKwhPerKm(r.speed[i], head) * dk
            }
        }
        return Conditions(tm, extra, climb, desc, ws.map { $0.tempC }.min(), ws.map { $0.tempC }.max(), ws.map { $0.windMs }.max())
    }
}

/** Gets heights and the forecast along a route from Open-Meteo (free, no key). */
enum ConditionsApi {
    private static func num(_ v: Double) -> String { String(format: "%.4f", locale: Locale(identifier: "en_US_POSIX"), v) }
    private static func get(_ url: String) async throws -> JSONValue? {
        try await Http.json(try Http.request(url, headers: [("User-Agent", Http.contactAgent)]))
    }

    /** Heights every few km along the route: distance along the route and metres above sea level. */
    static func elevation(_ r: RouteData) async throws -> (km: [Double], m: [Double])? {
        let spacing = max(3.0, r.totalKm / 300.0)
        var idx: [Int] = []
        var last = -1e9
        for i in 0..<r.size where r.km[i] - last >= spacing { idx.append(i); last = r.km[i] }
        if idx.last != r.size - 1 { idx.append(r.size - 1) }
        if idx.count < 2 { return nil }
        var out: [Double] = []
        var from = 0
        while from < idx.count {
            let chunk = Array(idx[from..<min(from + 100, idx.count)])
            from += 100
            let url = "https://api.open-meteo.com/v1/elevation?latitude=" + chunk.map { num(r.lat[$0]) }.joined(separator: ",") +
                "&longitude=" + chunk.map { num(r.lon[$0]) }.joined(separator: ",")
            guard case .object(let j)? = try await get(url), let part = parseElevation(j) else { return nil }
            out.append(contentsOf: part)
        }
        if out.count != idx.count { return nil }
        return (idx.map { r.km[$0] }, out)
    }

    static func parseElevation(_ j: JSONObject) -> [Double]? {
        guard let a = j.optJSONArray("elevation") else { return nil }
        let l = (0..<a.length()).map { a.optDouble($0, Double.nan) }
        return l.contains { $0.isNaN } ? nil : l
    }

    /** The forecast at about every 50 km, for the hour the car gets there. Empty when the trip is too far ahead. */
    static func weather(_ r: RouteData, _ departMs: Int64) async throws -> [WeatherSample] {
        if !forecastPossible(departMs) { return [] }
        let step = max(50.0, r.totalKm / 12.0)
        var idx: [Int] = []
        var last = -1e9
        for i in 0..<r.size where r.km[i] - last >= step { idx.append(i); last = r.km[i] }
        if idx.isEmpty { return [] }
        let url = "https://api.open-meteo.com/v1/forecast?latitude=" + idx.map { num(r.lat[$0]) }.joined(separator: ",") +
            "&longitude=" + idx.map { num(r.lon[$0]) }.joined(separator: ",") +
            "&hourly=temperature_2m,wind_speed_10m,wind_direction_10m&wind_speed_unit=ms&timeformat=unixtime&forecast_days=7"
        let body = try await get(url)
        let times = idx.map { departMs + Int64(r.min[$0] * 60_000.0) }
        return parseWeather(body, idx.map { r.km[$0] }, times)
    }

    /** Open-Meteo answers with one object for one place and a list of them for several. */
    static func parseWeather(_ body: JSONValue?, _ kms: [Double], _ timesMs: [Int64]) -> [WeatherSample] {
        var items: [JSONObject] = []
        if case .array(let a)? = body { items = a.objects() } else if case .object(let o)? = body { items = [o] }
        var out: [WeatherSample] = []
        for (n, item) in items.enumerated() {
            guard let h = item.optJSONObject("hourly"), let t = h.optJSONArray("time"), let temp = h.optJSONArray("temperature_2m"),
                  let ws = h.optJSONArray("wind_speed_10m"), let wd = h.optJSONArray("wind_direction_10m") else { continue }
            if n >= kms.count || t.length() == 0 { continue }
            let want = timesMs[n] / 1000
            var best = 0
            var bestD = Int64.max
            for k in 0..<t.length() { let d = abs(t.optLong(k) - want); if d < bestD { bestD = d; best = k } }
            let tc = temp.optDouble(best, Double.nan)
            let w = ws.optDouble(best, Double.nan)
            let d = wd.optDouble(best, Double.nan)
            if tc.isNaN || w.isNaN || d.isNaN { continue }
            out.append(WeatherSample(km: kms[n], tempC: tc, windMs: w, windFromDeg: d))
        }
        return out
    }

    /// Heights and forecast for a route, fetched side by side; nil when neither could be had.
    /// The forecast is asked twice if the first try fails (Open-Meteo sometimes drops the first call).
    static func load(_ r: RouteData, _ departMs: Int64) async -> Conditions? {
        async let elJob: ElevationBox? = heights(r)
        async let wJob: [WeatherSample] = forecast(r, departMs)
        let el = await elJob
        if let el = el { r.elevation = (el.km, el.m) }
        return ConditionsModel.build(r, el?.km, el?.m, await wJob)
    }

    private struct ElevationBox: Sendable {
        let km: [Double]
        let m: [Double]
        init(_ km: [Double], _ m: [Double]) { self.km = km; self.m = m }
    }

    private static func heights(_ r: RouteData) async -> ElevationBox? {
        if let known = r.elevation { return ElevationBox(known.km, known.m) }
        return await withTimeoutOrNil(14_000) { try await elevation(r).map { ElevationBox($0.km, $0.m) } }
    }

    private static func forecast(_ r: RouteData, _ departMs: Int64) async -> [WeatherSample] {
        var w: [WeatherSample] = []
        for _ in 0...1 {
            w = await withTimeoutOrNil(7_000) { try await weather(r, departMs) } ?? []
            if !w.isEmpty || !forecastPossible(departMs) || Task.isCancelled { break }
            try? await Task.sleep(nanoseconds: 1_200_000_000)
        }
        return w
    }

    static func forecastPossible(_ departMs: Int64) -> Bool { departMs <= nowMillis() + 6 * 86_400_000 }
}

/** A finished plan written out in full (route, stops, ferries), so a saved trip opens exactly as it was, without asking any server. */
enum PlanStore {
    private static func arr(_ a: [Double], _ digits: Int) -> JSONArray {
        let j = JSONArray()
        let f = pow(10.0, Double(digits))
        for v in a { j.put((v * f + 0.5).rounded(.down) / f) }
        return j
    }
    private static func darr(_ j: JSONArray?) -> [Double] {
        guard let j = j else { return [] }
        return (0..<j.length()).map { j.optDouble($0, 0.0) }
    }

    static func place(_ p: Place) -> JSONObject { JSONObject().put("n", p.name).put("d", p.detail).put("la", p.lat).put("lo", p.lon).put("c", p.country) }
    static func place(_ o: JSONObject) -> Place { Place(name: o.optString("n"), detail: o.optString("d"), lat: o.optDouble("la", 0), lon: o.optDouble("lo", 0), country: o.optString("c")) }

    static func route(_ r: RouteData) -> JSONObject {
        let ferries = JSONArray()
        for f in r.ferries {
            ferries.put(JSONObject().put("n", f.name).put("al", f.aLat).put("ao", f.aLon).put("bl", f.bLat).put("bo", f.bLon).put("m", f.minutes).put("i", f.idx).put("e", f.endIdx))
        }
        return JSONObject().put("lat", arr(r.lat, 5)).put("lon", arr(r.lon, 5)).put("km", arr(r.km, 3)).put("min", arr(r.min, 2)).put("speed", arr(r.speed, 1)).put("ferries", ferries)
    }

    static func route(_ o: JSONObject) -> RouteData? {
        let r = RouteData(darr(o.optJSONArray("lat")), darr(o.optJSONArray("lon")), darr(o.optJSONArray("km")), darr(o.optJSONArray("min")), darr(o.optJSONArray("speed")))
        if r.size < 2 || r.lon.count != r.size || r.km.count != r.size || r.min.count != r.size || r.speed.count != r.size { return nil }
        if let fs = o.optJSONArray("ferries") {
            r.ferries = fs.objects().map {
                Ferry(name: $0.optString("n"), aLat: $0.optDouble("al", 0), aLon: $0.optDouble("ao", 0), bLat: $0.optDouble("bl", 0), bLon: $0.optDouble("bo", 0),
                      minutes: $0.optDouble("m", 0), idx: $0.optInt("i"), endIdx: $0.optInt("e", -1))
            }
        }
        return r
    }

    private static func charger(_ c: PlanCharger) -> JSONObject {
        let o = JSONObject().put("id", c.id).put("n", c.name).put("op", c.operator).put("la", c.lat).put("lo", c.lon)
            .put("kw", c.kw).put("pts", c.points).put("i", c.idx).put("km", c.km).put("off", c.offKm).put("cur", c.currency)
        if let p = c.price { o.put("price", p) }
        if let f = c.free { o.put("free", f) }
        return o
    }

    private static func charger(_ o: JSONObject) -> PlanCharger {
        PlanCharger(id: o.optString("id"), name: o.optString("n"), operator: o.optString("op"), lat: o.optDouble("la", 0), lon: o.optDouble("lo", 0),
                    kw: o.optDouble("kw", 0), points: o.optInt("pts"), idx: o.optInt("i"), km: o.optDouble("km", 0), offKm: o.optDouble("off", 0),
                    price: o.num("price"), currency: o.optString("cur"), free: o.has("free") ? o.optInt("free") : nil)
    }

    static func plan(_ p: Plan) -> JSONObject {
        let stops = JSONArray()
        for s in p.stops {
            let alt = JSONArray()
            for a in s.alternatives { alt.put(charger(a)) }
            let o = JSONObject().put("c", charger(s.charger)).put("a", s.arrivePct).put("l", s.leavePct).put("m", s.minutes).put("k", s.kwh)
                .put("pin", s.pinned).put("at", s.atMin).put("alt", alt)
            if let c = s.cost { o.put("cost", c) }
            stops.put(o)
        }
        let o = JSONObject().put("stops", stops)
            .put("arrive", p.arrivePct).put("drive", p.driveMin).put("charge", p.chargeMin).put("total", p.totalMin).put("km", p.totalKm)
            .put("ok", p.ok).put("cur", p.currency).put("unpriced", p.unpriced).put("soc", arr(p.socAt, 1)).put("used", p.usedKwh)
        if let f = p.failKm { o.put("fail", f) }
        if let c = p.cost { o.put("cost", c) }
        return o
    }

    static func plan(_ o: JSONObject) -> Plan? {
        guard let st = o.optJSONArray("stops") else { return nil }
        let stops = st.objects().map { s -> Stop in
            Stop(charger: charger(s.optJSONObject("c") ?? JSONObject()), arrivePct: s.optDouble("a", 0), leavePct: s.optDouble("l", 0), minutes: s.optInt("m"), kwh: s.optDouble("k", 0),
                 cost: s.num("cost"), pinned: s.optBoolean("pin"), atMin: s.optDouble("at", 0), alternatives: (s.optJSONArray("alt")?.objects() ?? []).map { charger($0) })
        }
        return Plan(stops: stops, arrivePct: o.optDouble("arrive", 0), driveMin: o.optDouble("drive", 0), chargeMin: o.optInt("charge"), totalMin: o.optDouble("total", 0),
                    totalKm: o.optDouble("km", 0), ok: o.optBoolean("ok"), failKm: o.num("fail"), cost: o.num("cost"), currency: o.optString("cur"), unpriced: o.optInt("unpriced"),
                    socAt: darr(o.optJSONArray("soc")), usedKwh: o.optDouble("used", 0.0))
    }
}

/** A trip saved from the planner: its name, a few figures for the list, and how it was set up (see `Planner.saveTrip`). */
struct SavedTrip: Identifiable {
    var id: Int64
    var name: String
    var totalKm: Double
    /** Charging stops in the plan when it was saved. */
    var stops: Int
    var setup: JSONObject
}

/** The saved trips, kept in a file of their own (a trip saved "exactly as planned" holds the whole road). */
enum SavedTrips {
    private static let lock = NSLock()
    private static var cache: [SavedTrip]? = nil
    private static let most = 10

    private static var file: URL {
        let dir = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first ?? FileManager.default.temporaryDirectory
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir.appendingPathComponent("saved_trips.json")
    }

    static func all() -> [SavedTrip] {
        lock.lock(); defer { lock.unlock() }
        if let c = cache { return c }
        var out: [SavedTrip] = []
        if let text = try? String(contentsOf: file, encoding: .utf8), let arr = try? JSONArray(text) {
            for o in arr.objects() {
                guard let setup = o.optJSONObject("setup") else { continue }
                out.append(SavedTrip(id: o.optLong("id"), name: o.optString("name"), totalKm: o.optDouble("km", 0), stops: o.optInt("stops"), setup: setup))
            }
        }
        cache = out
        return out
    }

    private static func write(_ list: [SavedTrip]) {
        lock.lock(); defer { lock.unlock() }
        cache = list
        let arr = JSONArray()
        for t in list { arr.put(JSONObject().put("id", t.id).put("name", t.name).put("km", t.totalKm).put("stops", t.stops).put("setup", t.setup)) }
        try? arr.toString().write(to: file, atomically: true, encoding: .utf8)
    }

    /** The newest first; the oldest drop off the end. */
    static func add(_ t: SavedTrip) { write(Array(([t] + all()).prefix(most))) }
    static func delete(_ id: Int64) { write(all().filter { $0.id != id }) }
}

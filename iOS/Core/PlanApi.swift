import Foundation

// The free online services behind the trip planner, and reading their answers: a port of the Android app's
// plan/PlanApi.kt and plan/PlanParse.kt. All are OpenStreetMap-based and need no key.

/** A fast charger as OpenStreetMap describes it, before it is placed on a route. */
struct RawCharger: Equatable {
    var id: String
    var name: String
    var `operator`: String
    var lat: Double
    var lon: Double
    var kw: Double
    var points: Int
    var chargeTag: String
    /** Charge points free right now, when the source tells; nil = not known. */
    var free: Int? = nil
}

private func blank(_ s: String) -> Bool { s.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
private func orIfBlank(_ s: String, _ other: String) -> String { blank(s) ? other : s }

/** Reads the answers from the address search, the route service and the charger search. */
enum PlanParse {
    /** Photon (OpenStreetMap address search): a GeoJSON list of places. */
    static func places(_ j: JSONObject) -> [Place] {
        guard let arr = j.optJSONArray("features") else { return [] }
        var out: [Place] = []
        for i in 0..<arr.length() {
            guard let f = arr.optJSONObject(i), let c = f.optJSONObject("geometry")?.optJSONArray("coordinates"), c.length() >= 2 else { continue }
            let p = f.optJSONObject("properties") ?? JSONObject()
            let street = [p.optString("street"), p.optString("housenumber")].filter { !blank($0) }.joined(separator: " ")
            let city = ["city", "town", "village", "locality", "district", "county"].map { p.optString($0) }.first { !blank($0) } ?? ""
            let name = orIfBlank(orIfBlank(p.optString("name"), street), city)
            if blank(name) { continue }
            let cityLine = [p.optString("postcode"), city].filter { !blank($0) }.joined(separator: " ")
            var bits: [String] = []
            for b in [street == name ? "" : street, cityLine == name ? "" : cityLine, p.optString("country")] where !blank(b) && !bits.contains(b) { bits.append(b) }
            let place = Place(name: name, detail: bits.joined(separator: ", "), lat: c.optDouble(1), lon: c.optDouble(0), country: p.optString("countrycode").uppercased())
            if !out.contains(where: { $0.name == place.name && $0.detail == place.detail }) { out.append(place) }
        }
        return out
    }

    /** All the routes in an OSRM answer: the best one first, then the alternatives. */
    static func routes(_ j: JSONObject) -> [RouteData] {
        guard let arr = j.optJSONArray("routes") else { return [] }
        return (0..<arr.length()).compactMap { one(arr.optJSONObject($0)) }
    }

    private static func one(_ r: JSONObject?) -> RouteData? {
        guard let r = r else { return nil }
        let geometry = r.optString("geometry")
        if blank(geometry) { return nil }
        let (lat, lon) = Geo.decodePolyline(geometry, 6)
        if lat.count < 2 { return nil }
        var dist: [Double] = []
        var dur: [Double] = []
        if let legs = r.optJSONArray("legs") {
            for i in 0..<legs.length() {
                guard let a = legs.optJSONObject(i)?.optJSONObject("annotation"), let d = a.optJSONArray("distance"), let t = a.optJSONArray("duration"), d.length() == t.length() else { continue }
                for k in 0..<d.length() { dist.append(d.optDouble(k, 0.0)); dur.append(t.optDouble(k, 0.0)) }
            }
        }
        let fits = dist.count == lat.count - 1
        let rd = RouteData.build(lat, lon, fits ? dist : nil, fits ? dur : nil, r.optDouble("duration", 0.0))
        rd.ferries = ferries(r, rd)
        return rd
    }

    /** Car ferries: the steps OSRM marks with mode "ferry". */
    private static func ferries(_ r: JSONObject, _ rd: RouteData) -> [Ferry] {
        var out: [Ferry] = []
        guard let legs = r.optJSONArray("legs") else { return out }
        for i in 0..<legs.length() {
            guard let steps = legs.optJSONObject(i)?.optJSONArray("steps") else { continue }
            for k in 0..<steps.length() {
                guard let st = steps.optJSONObject(k), st.optString("mode") == "ferry" else { continue }
                let g = st.optString("geometry")
                if blank(g) { continue }
                let (la, lo) = Geo.decodePolyline(g, 6)
                if la.count < 2 { continue }
                out.append(Ferry(name: orIfBlank(st.optString("name"), "Ferry"), aLat: la[0], aLon: lo[0], bLat: la[la.count - 1], bLon: lo[lo.count - 1],
                                 minutes: st.optDouble("duration", 0.0) / 60.0, idx: Geo.project(rd, la[0], lo[0]).idx, endIdx: Geo.project(rd, la[la.count - 1], lo[lo.count - 1]).idx))
            }
        }
        return out
    }

    /** Names that point to a charger for buses or lorries (bus depots, truck charging), not for cars. */
    private static let notCarWords = try! NSRegularExpression(
        pattern: "(\\bbus(s|sen|depot|anlegg)?\\b|connectbus|unibuss|norgesbuss|tide buss|boreal|vy buss|nobina|\\bruter\\b|bussdepot|bussanlegg|truck|lastebil|milence|\\bhgv\\b)",
        options: [.caseInsensitive])
    static func notForCars(_ text: String) -> Bool {
        notCarWords.firstMatch(in: text, options: [], range: NSRange(location: 0, length: (text as NSString).length)) != nil
    }

    /** Overpass answer: charging stations with a CCS plug. */
    static func chargers(_ j: JSONObject) -> [RawCharger] {
        guard let els = j.optJSONArray("elements") else { return [] }
        var out: [RawCharger] = []
        for i in 0..<els.length() {
            guard let e = els.optJSONObject(i) else { continue }
            let center = e.optJSONObject("center")
            guard let la = e.has("lat") ? e.optDouble("lat") : center?.optDouble("lat"), let lo = e.has("lon") ? e.optDouble("lon") : center?.optDouble("lon") else { continue }
            if la.isNaN || lo.isNaN { continue }
            let t = e.optJSONObject("tags") ?? JSONObject()
            // Not open to ordinary cars: private, staff only, or for buses and lorries.
            if ["private", "no", "permit", "employees", "delivery"].contains(t.optString("access")) || t.optString("motorcar") == "no" || t.optString("motor_vehicle") == "no" { continue }
            if (t.optString("bus") == "designated" || t.optString("hgv") == "designated") && t.optString("motorcar") != "yes" { continue }
            if notForCars(["name", "operator", "brand", "network"].map { t.optString($0) }.joined(separator: " ")) && t.optString("motorcar") != "yes" { continue }
            var maxKw = 0.0
            for k in t.keys() where k.hasSuffix(":output") || k == "maxpower" || k == "charging_station:output" {
                if let kw = kwOf(t.optString(k)), kw > maxKw { maxKw = kw }
            }
            let op = ["operator", "brand", "network"].map { t.optString($0) }.first { !blank($0) } ?? ""
            let name = orIfBlank(orIfBlank(t.optString("name"), op), "Charging station")
            func count(_ key: String) -> Int? {
                guard let n = Int(t.optString(key).trimmingCharacters(in: .whitespaces)), (1...200).contains(n) else { return nil }
                return n
            }
            let points = count("socket:type2_combo") ?? count("capacity") ?? 0
            out.append(RawCharger(id: "osm-\(e.optString("type"))-\(e.optLong("id"))", name: name, operator: op, lat: la, lon: lo, kw: maxKw, points: points, chargeTag: t.optString("charge")))
        }
        return out
    }

    private static let number = try! NSRegularExpression(pattern: "([0-9]+(?:\\.[0-9]+)?)")

    /** "150 kW", "150", "150000 W", "0.35 MW", "50 kW;150 kW" → the highest, in kW. */
    static func kwOf(_ raw: String) -> Double? {
        var best: Double? = nil
        for piece in raw.lowercased().components(separatedBy: CharacterSet(charactersIn: ";/,")) {
            let part = piece.trimmingCharacters(in: .whitespaces)
            let ns = part as NSString
            guard let m = number.firstMatch(in: part, options: [], range: NSRange(location: 0, length: ns.length)), let num = Double(ns.substring(with: m.range(at: 1))) else { continue }
            let kw: Double
            if part.contains("mw") { kw = num * 1000 } else if part.contains("kw") || part.contains("kva") { kw = num } else if num > 1000 { kw = num / 1000 } else { kw = num }
            if (1.0...1500.0).contains(kw) && (best == nil || kw > best!) { best = kw }
        }
        return best
    }
}

/// What a kWh costs at a charger. There is no free, open source of live prices, so this uses the price written on
/// the charger in OpenStreetMap when there is one, and otherwise the operator's usual drop-in price from a small
/// table shipped with the app.
final class Prices: @unchecked Sendable {
    private struct Country { let currency: String; let ops: [(NSRegularExpression, Double, Int)] }
    private var countries: [String: Country] = [:]
    /** When the table was last checked, e.g. "2026-10". */
    private(set) var asOf = ""

    init(_ json: String) {
        guard let j = try? JSONObject(json) else { return }
        asOf = j.optString("asOf")
        for k in j.keys() {
            guard let c = j.optJSONObject(k), let ops = c.optJSONObject("ops") else { continue }
            var list: [(NSRegularExpression, Double, Int)] = []
            for name in ops.keys() {
                let pattern = "(^|[^\\p{L}])" + NSRegularExpression.escapedPattern(for: name.lowercased()) + "($|[^\\p{L}])"
                if let re = try? NSRegularExpression(pattern: pattern) { list.append((re, ops.optDouble(name), pattern.count)) }
            }
            // Longest names first, so "circle k" wins over a shorter name inside it.
            countries[k.uppercased()] = Country(currency: c.optString("cur"), ops: stableSorted(list) { $0.2 > $1.2 })
        }
    }

    private static let tagged = try! NSRegularExpression(pattern: "([0-9]+(?:[.,][0-9]+)?)\\s*(eur|€|nok|kr|sek|dkk|gbp|£|chf)\\s*/\\s*kwh")

    /** Price per kWh and its currency, or nil when it isn't known. */
    func find(_ country: String, _ operatorText: String, _ chargeTag: String) -> (Double, String)? {
        let tag = chargeTag.lowercased()
        let ns = tag as NSString
        if let m = Prices.tagged.firstMatch(in: tag, options: [], range: NSRange(location: 0, length: ns.length)) {
            let v = Double(ns.substring(with: m.range(at: 1)).replacingOccurrences(of: ",", with: "."))
            let cur: String
            switch ns.substring(with: m.range(at: 2)) {
            case "eur", "€": cur = "€"
            case "gbp", "£": cur = "£"
            case "chf": cur = "CHF"
            case "sek": cur = "SEK"
            case "dkk": cur = "DKK"
            default: cur = "kr"
            }
            if let v = v, v > 0 { return (v, cur) }
        }
        guard let c = countries[country.uppercased()] else { return nil }
        let text = operatorText.lowercased()
        let range = NSRange(location: 0, length: (text as NSString).length)
        guard let hit = c.ops.first(where: { $0.0.firstMatch(in: text, options: [], range: range) != nil }) else { return nil }
        return (hit.1, c.currency)
    }

    /** Rough outlines (south, west, north, east) of the countries in the price table. */
    private static let boxes: [(String, [Double])] = [
        ("NO", [57.9, 4.5, 71.2, 31.1]),
        ("DE", [47.27, 5.87, 55.06, 15.04]),
        ("NL", [50.75, 3.36, 53.56, 7.23]),
        ("BE", [49.5, 2.54, 51.5, 6.41]),
        ("FR", [42.33, -4.8, 51.09, 8.23]),
        ("LU", [49.45, 5.73, 50.18, 6.53]),
    ]

    /// The country of a charger on a route that crosses a border, or "" when it can't be told: only when exactly
    /// one outline holds the point. Near borders the outlines overlap, and there the price stays unknown rather
    /// than wrong. Same as the Android app.
    static func countryAt(_ lat: Double, _ lon: Double) -> String {
        let hits = boxes.filter { lat >= $0.1[0] && lat <= $0.1[2] && lon >= $0.1[1] && lon <= $0.1[3] }
        return hits.count == 1 ? hits[0].0 : ""
    }
}

enum PlanApi {
    private static func num(_ v: Double) -> String { String(format: "%.5f", locale: Locale(identifier: "en_US_POSIX"), v) }
    private static func get(_ url: String) async throws -> JSONValue? {
        try await Http.json(try Http.request(url, headers: [("User-Agent", Http.contactAgent)]))
    }
    private static func cancelled(_ e: Error) -> Bool { e is CancellationError || (e as? URLError)?.code == .cancelled }

    /** Address search while typing (Photon). Results near `lat`/`lon` come first. */
    static func search(_ q: String, _ lat: Double?, _ lon: Double?, _ lang: String) async throws -> [Place] {
        var url = "https://photon.komoot.io/api/?q=" + urlEncode(q) + "&limit=7"
        if let lat = lat, let lon = lon { url += "&lat=" + num(lat) + "&lon=" + num(lon) }
        let two = String(lang.prefix(2))
        if ["en", "de", "fr"].contains(two) { url += "&lang=" + two }
        guard case .object(let j)? = try await get(url) else { return [] }
        return PlanParse.places(j)
    }

    private static let routers = [
        "https://routing.openstreetmap.de/routed-car/route/v1/driving/",
        "https://router.project-osrm.org/route/v1/driving/",
    ]

    /// Up to three different ways to drive the trip. The router's own alternatives come first; when it has fewer
    /// than three (often, and always with via stops), the trip is also routed through a point to each side of the
    /// middle of the main route, and real alternatives among those are kept.
    static func routes(_ a: Place, _ b: Place, _ via: [Place] = []) async throws -> [RouteData] {
        // A second router (Valhalla) alongside OSRM: it takes car ferries where they save time (e.g. Horten–Moss),
        // which OSRM tends to drive around, and gives its own alternatives.
        async let vJob: [RouteData]? = withTimeoutOrNil(15_000) { try await valhallaRoutes(a, b, via) }
        let osrm = try await moreRoutes(a, b, via)
        let r0 = osrm[0]
        let v = await vJob ?? []
        try Task.checkCancellation()
        // All candidates, best guess of real time first (a ferry also means waiting for it), doubles dropped.
        func guess(_ r: RouteData) -> Double { r.totalMin + Double(r.ferries.count) * 12.0 }
        let pool = stableSorted((osrm + v).filter { $0.totalMin <= r0.totalMin * 1.4 && $0.totalKm <= r0.totalKm * 1.5 }) { guess($0) < guess($1) }
        var out: [RouteData] = []
        for r in pool {
            if out.count >= 3 { break }
            if out.contains(where: { overlap(r, $0) > 0.85 }) { continue }
            out.append(r)
        }
        // A route with a ferry is always offered when one was found, so the choice is there.
        if let ferry = pool.first(where: { !$0.ferries.isEmpty }), !out.contains(where: { !$0.ferries.isEmpty }), !out.contains(where: { overlap(ferry, $0) > 0.85 }) {
            if out.count >= 3 { out.remove(at: 2) }
            out.append(ferry)
        }
        if out.isEmpty { out.append(r0) }
        return out
    }

    private static func moreRoutes(_ a: Place, _ b: Place, _ via: [Place]) async throws -> [RouteData] {
        var rs = try await osrmRoutes(a, b, via)
        let r0 = rs[0]
        if rs.count >= 3 || r0.totalKm < 15 || r0.size < 10 { return rs }
        if Geo.km(a.lat, a.lon, b.lat, b.lon) < 1.0 { return rs }   // a round trip: the detours would only be spurs at the far end
        let viaKm = via.map { r0.km[Geo.project(r0, $0.lat, $0.lon).idx] }
        let points = detourPoints(r0)
        var found = [(RouteData, Double, Double)?](repeating: nil, count: points.count)
        await withTaskGroup(of: (Int, RouteData?).self) { group in
            for (n, p) in points.enumerated() {
                group.addTask {
                    var withPoint = via
                    withPoint.insert(Place(name: "", detail: "", lat: p.0, lon: p.1), at: viaKm.filter { $0 < p.2 }.count)
                    let v = withPoint
                    let r: RouteData? = await withTimeoutOrNil(15_000) { try await osrmRoutes(a, b, v).first }
                    return (n, r)
                }
            }
            for await (n, r) in group { if let r = r { found[n] = (r, points[n].0, points[n].1) } }
        }
        try Task.checkCancellation()
        for c in found {
            if rs.count >= 3 { break }
            guard let (r, la, lo) = c else { continue }
            if r.totalKm > r0.totalKm * 1.4 || r.totalMin > r0.totalMin * 1.4 { continue }
            if spur(r, la, lo) { continue }
            if rs.contains(where: { overlap(r, $0) > 0.8 }) { continue }
            rs.append(r)
        }
        return rs
    }

    /** Routes from Valhalla (FOSSGIS' public server), which takes car ferries where they save time. */
    private static func valhallaRoutes(_ a: Place, _ b: Place, _ via: [Place]) async throws -> [RouteData] {
        let locs = JSONArray()
        for p in [a] + via + [b] { locs.put(JSONObject().put("lat", p.lat).put("lon", p.lon).put("type", "break")) }
        let body = JSONObject().put("locations", locs).put("costing", "auto")
            .put("costing_options", JSONObject().put("auto", JSONObject().put("use_ferry", 1.0)))
            .put("directions_options", JSONObject().put("units", "kilometers"))
        if via.isEmpty { body.put("alternates", 2) }
        let req = try Http.request("https://valhalla1.openstreetmap.de/route", method: "POST",
                                   headers: [("User-Agent", Http.contactAgent), ("Content-Type", "application/json")], body: Data(body.toString().utf8))
        guard case .object(let j)? = try await Http.json(req) else { return [] }
        var trips: [JSONObject] = []
        if let t = j.optJSONObject("trip") { trips.append(t) }
        if let arr = j.optJSONArray("alternates") { for i in 0..<arr.length() { if let t = arr.optJSONObject(i)?.optJSONObject("trip") { trips.append(t) } } }
        return trips.compactMap { valhallaTrip($0) }
    }

    /** One Valhalla trip as a route. Its ferry time includes a guessed wait; that is cut to the crossing, as the planner adds the real wait. */
    private static func valhallaTrip(_ trip: JSONObject) -> RouteData? {
        guard let legs = trip.optJSONArray("legs") else { return nil }
        var lat: [Double] = []
        var lon: [Double] = []
        var segS: [Double] = []
        var ferryParts: [(String, Int, Int)] = []   // name, first point, last point (in the whole route)
        for li in 0..<legs.length() {
            guard let leg = legs.optJSONObject(li) else { continue }
            let (la, lo) = Geo.decodePolyline(leg.optString("shape"), 6)
            if la.count < 2 { continue }
            let skip = lat.isEmpty ? 0 : 1      // each leg starts where the last one ended
            let base = lat.count - skip
            for k in skip..<la.count { lat.append(la[k]); lon.append(lo[k]) }
            var sec = [Double](repeating: 0, count: la.count - 1)
            if let ms = leg.optJSONArray("maneuvers") {
                for mi in 0..<ms.length() {
                    guard let m = ms.optJSONObject(mi) else { continue }
                    let s0 = m.optInt("begin_shape_index")
                    let s1 = min(m.optInt("end_shape_index"), la.count - 1)
                    if s1 <= s0 || s0 < 0 { continue }
                    // Spread the maneuver's time over its stretches by length.
                    let lens = (s0..<s1).map { Geo.km(la[$0], lo[$0], la[$0 + 1], lo[$0 + 1]) }
                    let tot = max(lens.reduce(0, +), 1e-6)
                    let isFerry = m.optInt("type") == 28 || m.optBoolean("ferry") || m.optString("travel_type") == "ferry"
                    // A car ferry: about 22 km/h plus 5 minutes to drive on and off.
                    let t = isFerry ? min(m.optDouble("time", 0.0), m.optDouble("length", tot) / 22.0 * 3600 + 300) : m.optDouble("time", 0.0)
                    for k in s0..<s1 { sec[k] += t * lens[k - s0] / tot }
                    if isFerry {
                        let name = m.optJSONArray("street_names")?.optString(0) ?? ""
                        ferryParts.append((blank(name) ? "Ferry" : name, base + s0, base + s1))
                    }
                }
            }
            segS.append(contentsOf: sec)
        }
        if lat.count < 2 || segS.count != lat.count - 1 { return nil }
        let segM = (0..<(lat.count - 1)).map { Geo.km(lat[$0], lon[$0], lat[$0 + 1], lon[$0 + 1]) * 1000 }
        let rd = RouteData.build(lat, lon, segM, segS, segS.reduce(0, +))
        rd.ferries = ferryParts.map { (n, i0, i1) in
            Ferry(name: n, aLat: lat[i0], aLon: lon[i0], bLat: lat[i1], bLon: lon[i1], minutes: max(rd.min[i1] - rd.min[i0], 1.0), idx: i0, endIdx: i1)
        }
        return rd
    }

    private static func pointAt(_ r: RouteData, _ km: Double) -> Int { r.km.firstIndex { $0 >= km } ?? (r.size - 1) }

    /** Points to each side of the main route, about a tenth of its length away from it. */
    private static func detourPoints(_ r: RouteData) -> [(Double, Double, Double)] {
        let total = r.totalKm
        let d = min(max(total * 0.10, 4.0), 60.0)
        func side(_ frac: Double, _ dir: Double) -> (Double, Double, Double) {
            let mid = pointAt(r, total * frac)
            let i0 = pointAt(r, total * frac - total * 0.05)
            let i1 = pointAt(r, total * frac + total * 0.05)
            let cosMid = cos(r.lat[mid] * Double.pi / 180)
            let brg = atan2((r.lon[i1] - r.lon[i0]) * cosMid, r.lat[i1] - r.lat[i0]) + dir * Double.pi / 2
            return (r.lat[mid] + d * cos(brg) / 110.57, r.lon[mid] + d * sin(brg) / (111.32 * cosMid), total * frac)
        }
        return [side(0.5, 1), side(0.5, -1), side(0.35, 1), side(0.65, -1)]
    }

    /** Share of route `r` (sampled about every km) that runs along route `o`. */
    private static func overlap(_ r: RouteData, _ o: RouteData) -> Double {
        var n = 0
        var on = 0
        var next = 0.0
        for i in 0..<r.size {
            if r.km[i] < next { continue }
            next = r.km[i] + max(1.0, r.totalKm / 300)
            n += 1
            if Geo.project(o, r.lat[i], r.lon[i]).off < 0.3 { on += 1 }
        }
        return n == 0 ? 1.0 : Double(on) / Double(n)
    }

    /** True when the route only drives out to the detour point and back the same way. */
    private static func spur(_ r: RouteData, _ lat: Double, _ lon: Double) -> Bool {
        let j = Geo.project(r, lat, lon).idx
        return [0.5, 1.0, 2.0, 4.0].contains { s in
            let i0 = max(pointAt(r, r.km[j] - s), 0)
            let i1 = pointAt(r, r.km[j] + s)
            return i0 != i1 && Geo.km(r.lat[i0], r.lon[i0], r.lat[i1], r.lon[i1]) < 0.3
        }
    }

    private static func osrmRoutes(_ a: Place, _ b: Place, _ via: [Place]) async throws -> [RouteData] {
        let noRoute = "No road route found between these places"
        let way = ([a] + via + [b]).map { "\(num($0.lon)),\(num($0.lat))" }.joined(separator: ";")
        // Servers differ in what they accept: ask for 2 alternatives, then 1, then none.
        let variants = via.isEmpty ? ["&alternatives=2", "&alternatives=true", ""] : [""]
        var last: Error? = nil
        for base in routers {
            var done = false
            for alt in variants {
                do {
                    let url = base + way + "?overview=full&geometries=polyline6&annotations=distance,duration&steps=true" + alt
                    var rs: [RouteData] = []
                    if case .object(let j)? = try await get(url) { rs = PlanParse.routes(j).filter { $0.totalKm > 0.05 } }
                    if !rs.isEmpty { return Array(rs.prefix(3)) }
                    last = ApiException(0, noRoute); done = true
                    break
                } catch let e as ApiException {
                    last = e.code == 400 ? ApiException(0, noRoute) : e
                    if e.code != 400 { break }
                } catch let e as URLError {
                    if e.code == .cancelled { throw e }
                    last = e
                    break
                }
            }
            if done { break }
        }
        throw last ?? ApiException(0, noRoute)
    }

    // ---------------- ferries ----------------

    private static let ferryLock = NSLock()
    private static var ferryCache: [String: Int64?] = [:]

    /// The next departure of a car ferry at or after `atMs`: from Entur's public timetable in Norway, else from
    /// Transitous; nil when the crossing isn't found.
    static func ferryDeparture(_ f: Ferry, _ atMs: Int64) async -> Int64? {
        // Asked once per crossing and quarter of an hour: the plan is worked out again on every small change.
        let key = "\(num(f.aLat)),\(num(f.aLon)),\(num(f.bLat)),\(num(f.bLon)),\(atMs / 900_000)"
        if let hit = cachedFerry(key) { return hit }
        let norway = (57.5...71.5).contains(f.aLat) && (4.0...31.5).contains(f.aLon)
        var t: Int64? = nil
        if norway { t = await withTimeoutOrNil(5_000) { try await enturDeparture(f, atMs) } }
        if t == nil { t = await withTimeoutOrNil(7_000) { try await transitousDeparture(f, atMs) } }
        if Task.isCancelled { return t }
        keepFerry(key, t)
        return t
    }

    private static func cachedFerry(_ key: String) -> Int64?? {
        ferryLock.lock(); defer { ferryLock.unlock() }
        return ferryCache[key]
    }

    private static func keepFerry(_ key: String, _ t: Int64?) {
        ferryLock.lock(); defer { ferryLock.unlock() }
        if ferryCache.count > 200 { ferryCache.removeAll() }
        ferryCache[key] = .some(t)
    }

    private static func isoMillis(_ s: String) -> Int64? {
        let f = ISO8601DateFormatter()
        f.formatOptions = [.withInternetDateTime]
        if let d = f.date(from: s) { return Int64(d.timeIntervalSince1970 * 1000) }
        f.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        return f.date(from: s).map { Int64($0.timeIntervalSince1970 * 1000) }
    }

    private static func iso(_ ms: Int64) -> String {
        let f = ISO8601DateFormatter()
        f.formatOptions = [.withInternetDateTime]
        return f.string(from: Date(timeIntervalSince1970: Double(ms / 1000)))
    }

    /** The next ferry between two quays in Transitous' timetables (community-run); nil when it has none for this crossing. */
    private static func transitousDeparture(_ f: Ferry, _ atMs: Int64) async throws -> Int64? {
        let url = "https://api.transitous.org/api/v6/plan?fromPlace=\(num(f.aLat)),\(num(f.aLon))&toPlace=\(num(f.bLat)),\(num(f.bLon))" +
            "&time=\(urlEncode(iso(atMs)))&transitModes=FERRY&directModes=&maxTransfers=0&searchWindow=10800&numItineraries=3"
        guard case .object(let j)? = try await get(url), let its = j.optJSONArray("itineraries") else { return nil }
        var best: Int64? = nil
        for i in 0..<its.length() {
            guard let legs = its.optJSONObject(i)?.optJSONArray("legs") else { continue }
            for l in legs.objects() where l.optString("mode") == "FERRY" {
                if let t = isoMillis(l.optString("startTime")), t >= atMs - 60_000, best == nil || t < best! { best = t }
                break
            }
        }
        return best
    }

    /** Entur's public timetable (Norway). */
    private static func enturDeparture(_ f: Ferry, _ atMs: Int64) async throws -> Int64? {
        func loc(_ la: Double, _ lo: Double) -> JSONObject { JSONObject().put("coordinates", JSONObject().put("latitude", la).put("longitude", lo)) }
        let query = "query($from: Location!, $to: Location!, $dt: DateTime) { trip(from: $from, to: $to, dateTime: $dt, numTripPatterns: 3, " +
            "modes: {accessMode: foot, egressMode: foot, transportModes: [{transportMode: water}]}) { tripPatterns { legs { mode expectedStartTime } } } }"
        let body = JSONObject().put("query", query).put("variables", JSONObject().put("from", loc(f.aLat, f.aLon)).put("to", loc(f.bLat, f.bLon)).put("dt", iso(atMs)))
        let req = try Http.request("https://api.entur.io/journey-planner/v3/graphql", method: "POST",
                                   headers: [("ET-Client-Name", "lionflow-app"), ("User-Agent", Http.contactAgent), ("Content-Type", "application/json")],
                                   body: Data(body.toString().utf8))
        guard case .object(let j)? = try await Http.json(req), let pats = j.optJSONObject("data")?.optJSONObject("trip")?.optJSONArray("tripPatterns") else { return nil }
        var best: Int64? = nil
        for i in 0..<pats.length() {
            guard let legs = pats.optJSONObject(i)?.optJSONArray("legs") else { continue }
            for l in legs.objects() where l.optString("mode") == "water" {
                guard let t = isoMillis(l.optString("expectedStartTime")) else { continue }
                if t >= atMs - 60_000, best == nil || t < best! { best = t }
                break
            }
        }
        return best
    }

    // ---------------- chargers ----------------

    /// Fast chargers (with a CCS plug) near the route: ready-made map tiles first, the live search if those are not
    /// available. With `zones`, only those stretches of the route are looked at.
    static func chargers(_ r: RouteData, _ zones: [ClosedRange<Int>]? = nil) async throws -> [RawCharger] {
        if let zones = zones {
            // Only the stretches where a stop could be needed: each is looked up on its own, all at once.
            var all: [[RawCharger]] = Array(repeating: [], count: zones.count)
            try await withThrowingTaskGroup(of: (Int, [RawCharger]).self) { group in
                for (n, z) in zones.enumerated() { group.addTask { (n, try await chargers(r.slice(z.lowerBound, z.upperBound))) } }
                for try await (n, list) in group { all[n] = list }
            }
            var seen = Set<String>()
            return all.flatMap { $0 }.filter { seen.insert($0.id).inserted }
        }
        do {
            if let tiles = try await ChargerTiles.shared.load(r) { return tiles }
        } catch {
            if cancelled(error) { throw error }
        }
        return try await live(r)
    }

    /** Fast chargers within about 1.5 km of one place (a stop on the way): the map tiles, else Overpass. */
    static func chargersNear(_ lat: Double, _ lon: Double) async throws -> [RawCharger] {
        do {
            if let near = try await ChargerTiles.shared.near(lat, lon, 1.6) { return near }
        } catch {
            if cancelled(error) { throw error }
        }
        let q = "[out:json][timeout:20];(" +
            "node[\"amenity\"=\"charging_station\"][\"socket:type2_combo\"](around:1600,\(num(lat)),\(num(lon)));" +
            "way[\"amenity\"=\"charging_station\"][\"socket:type2_combo\"](around:1600,\(num(lat)),\(num(lon)));" +
            ");out center 40;"
        return PlanParse.chargers(try await OsmChargers.raw(q))
    }

    /** Fast chargers (with a CCS plug) within about 2 km of the route, asked of the free Overpass servers. */
    private static func live(_ r: RouteData) async throws -> [RawCharger] {
        // Boxes around each ~40 km of the route. A box search with a plug filter is answered far quicker than
        // "everything near this long line"; chargers too far from the road are dropped afterwards.
        var boxes = ""
        var i = 0
        while i < r.size - 1 {
            var s = 90.0, n = -90.0, w = 180.0, e = -180.0
            let startKm = r.km[i]
            var k = i
            func take(_ p: Int) {
                if r.lat[p] < s { s = r.lat[p] }
                if r.lat[p] > n { n = r.lat[p] }
                if r.lon[p] < w { w = r.lon[p] }
                if r.lon[p] > e { e = r.lon[p] }
            }
            while k < r.size && (r.km[k] - startKm <= 40.0 || k == i) { take(k); k += 1 }
            if k < r.size { take(k) }   // reach to the first point of the next stretch, so no gap is left between boxes
            let padLat = 0.025
            let padLon = 0.025 / max(cos((s + n) / 2 * Double.pi / 180), 0.2)
            let box = "(\(num(s - padLat)),\(num(w - padLon)),\(num(n + padLat)),\(num(e + padLon)))"
            boxes += "node[\"amenity\"=\"charging_station\"][\"socket:type2_combo\"]\(box);"
            boxes += "way[\"amenity\"=\"charging_station\"][\"socket:type2_combo\"]\(box);"
            boxes += "node[\"amenity\"=\"charging_station\"][\"socket:tesla_supercharger_ccs\"]\(box);"
            i = k
        }
        let q = "[out:json][timeout:25];(\(boxes));out center 2000;"
        return PlanParse.chargers(try await OsmChargers.raw(q))
    }
}

/// Fast-charger map tiles (2x2 degrees) built weekly by GitHub Actions from OpenStreetMap and served from the
/// repository's "chargers" branch. A route touches a handful of small files, which arrive in a second or two, far
/// quicker than asking the busy free Overpass servers.
actor ChargerTiles {
    static let shared = ChargerTiles()
    private let base = "https://raw.githubusercontent.com/thocubeat/lionflow/chargers/"
    private let day: Int64 = 24 * 3600 * 1000
    private var covered: [[Double]]? = nil   // south, west, north, east of every area the tiles cover
    private var builtAt: Int64 = 0
    private var cache: [String: (Int64, [RawCharger])] = [:]

    private func tile(_ lat: Double, _ lon: Double) -> String { "\(Int((lat / 2).rounded(.down)))_\(Int((lon / 2).rounded(.down)))" }

    private nonisolated func fetch(_ path: String) async throws -> JSONObject? {
        do {
            if case .object(let j)? = try await Http.json(try Http.request(base + path, headers: [("User-Agent", Http.contactAgent)])) { return j }
            return nil
        } catch let e as ApiException {
            if e.code == 404 { return nil }
            throw e
        }
    }

    private func areas() async throws -> [[Double]]? {
        let now = nowMillis()
        if covered == nil || now - builtAt > day {
            guard let m = try await fetch("meta.json"), let arr = m.optJSONArray("covered") else { return nil }
            covered = (0..<arr.length()).compactMap { i in arr.optJSONArray(i).map { a in (0..<4).map { a.optDouble($0) } } }
            builtAt = now
        }
        return covered
    }

    private func covers(_ have: [[Double]], _ id: String) -> Bool {
        let parts = id.components(separatedBy: "_").compactMap { Int($0) }
        if parts.count != 2 { return false }
        let la = Double(parts[0] * 2) + 1.0
        let lo = Double(parts[1] * 2) + 1.0
        return have.contains { la >= $0[0] && la <= $0[2] && lo >= $0[1] && lo <= $0[3] }
    }

    private func fresh(_ id: String, _ now: Int64) -> Bool {
        guard let c = cache[id] else { return false }
        return now - c.0 < 7 * day
    }

    private func fill(_ ids: [String], _ now: Int64) async throws {
        let missing = ids.filter { !fresh($0, now) }
        if missing.isEmpty { return }
        var loaded: [(String, JSONObject?)] = []
        try await withThrowingTaskGroup(of: (String, JSONObject?).self) { group in
            for id in missing { group.addTask { (id, try await self.fetch("t/\(id).json")) } }
            for try await one in group { loaded.append(one) }
        }
        for (id, j) in loaded { cache[id] = (now, j.map { PlanParse.chargers($0) } ?? []) }
    }

    /** The chargers within `km` of a place, or nil when the tiles don't cover it or can't be had. */
    func near(_ lat: Double, _ lon: Double, _ km: Double) async throws -> [RawCharger]? {
        guard let have = try await areas() else { return nil }
        let dLat = km / 111.0
        let dLon = km / (111.0 * max(cos(lat * Double.pi / 180), 0.2))
        var ids: [String] = []
        for a in [-dLat, dLat] { for b in [-dLon, dLon] { let t = tile(lat + a, lon + b); if !ids.contains(t) { ids.append(t) } } }
        if !ids.allSatisfy({ covers(have, $0) }) { return nil }
        try await fill(ids, nowMillis())
        var seen = Set<String>()
        return ids.flatMap { cache[$0]?.1 ?? [] }.filter { Geo.km(lat, lon, $0.lat, $0.lon) <= km && seen.insert($0.id).inserted }
    }

    /** The chargers near the route, or nil when the tiles can't be had (then the live search is used). */
    func load(_ r: RouteData) async throws -> [RawCharger]? {
        guard let have = try await areas() else { return nil }
        var need: [String] = []
        var needSet = Set<String>()
        for i in 0..<r.size {
            for dy in [-0.05, 0.05] { for dx in [-0.08, 0.08] { let t = tile(r.lat[i] + dy, r.lon[i] + dx); if needSet.insert(t).inserted { need.append(t) } } }
        }
        // Every tile must lie inside an area the tiles cover; otherwise the live search is used.
        if !need.allSatisfy({ covers(have, $0) }) { return nil }
        try await fill(need, nowMillis())
        // Keep only what is near the road: mark small grid cells along the route (and their neighbours).
        var cells = Set<Int64>()
        func mark(_ la: Double, _ lo: Double) {
            let cy = Int64((la / 0.03).rounded(.down))
            let cx = Int64((lo / 0.06).rounded(.down))
            for a in -1...1 { for b in -1...1 { cells.insert((cy + Int64(a)) * 1_000_000 + (cx + Int64(b))) } }
        }
        for i in 0..<r.size {
            mark(r.lat[i], r.lon[i])
            if i + 1 < r.size {
                let steps = Int((r.km[i + 1] - r.km[i]) / 2.0)
                if steps >= 1 {
                    for k in 1...steps {
                        let f = Double(k) / Double(steps + 1)
                        mark(r.lat[i] + (r.lat[i + 1] - r.lat[i]) * f, r.lon[i] + (r.lon[i + 1] - r.lon[i]) * f)
                    }
                }
            }
        }
        var out: [RawCharger] = []
        for id in need {
            for c in cache[id]?.1 ?? [] {
                let key = Int64((c.lat / 0.03).rounded(.down)) * 1_000_000 + Int64((c.lon / 0.06).rounded(.down))
                if cells.contains(key) { out.append(c) }
            }
        }
        return out
    }
}

import Foundation

// MARK: Weather: MET Norway Locationforecast (free, no key)

struct WeatherHour: Equatable {
    var timeMillis: Int64
    var tempC: Double
    var symbol: String
}

struct Weather: Equatable {
    var tempC: Double
    var windMs: Double
    var symbol: String
    var hours: [WeatherHour]
    var tomorrowMorningC: Double?

    var feelsLikeC: Double {
        // Wind chill (valid for t <= 10 °C and wind > 1.3 m/s), otherwise the air temperature.
        let v = windMs * 3.6
        if tempC <= 10 && v > 4.8 {
            return 13.12 + 0.6215 * tempC - 11.37 * pow(v, 0.16) + 0.3965 * tempC * pow(v, 0.16)
        }
        return tempC
    }
}

enum WeatherApi {
    static func forecast(_ lat: Double, _ lon: Double) async throws -> Weather {
        let url = "https://api.met.no/weatherapi/locationforecast/2.0/compact?lat=\(Fmt.fixed(lat, 4))&lon=\(Fmt.fixed(lon, 4))"
        let req = try Http.request(url, headers: [("User-Agent", Http.contactAgent)])
        guard case .object(let j)? = try await Http.json(req) else { throw ApiException(0, "No forecast data") }
        return try parse(j, now: nowMillis(), calendar: Calendar.current)
    }

    /** Reads MET's answer. `now` and `calendar` say what "the coming hours" and "tomorrow at 7" mean. */
    static func parse(_ j: JSONObject, now: Int64, calendar: Calendar) throws -> Weather {
        var hours: [(WeatherHour, Double)] = []
        for t in j.obj("properties")?.optJSONArray("timeseries")?.objects() ?? [] {
            // MET writes times as "2026-11-26T09:00:00Z" only.
            let text = t.optString("time")
            guard text.hasSuffix("Z"), !text.contains("."), let time = VehicleStatus.parseIso(text), let details = t.obj("data", "instant", "details") else { continue }
            let sym = t.obj("data", "next_1_hours", "summary")?.str("symbol_code") ?? t.obj("data", "next_6_hours", "summary")?.str("symbol_code") ?? "cloudy"
            hours.append((WeatherHour(timeMillis: time, tempC: details.optDouble("air_temperature"), symbol: sym), details.optDouble("wind_speed", 0.0)))
        }
        guard let firstOfAll = hours.first else { throw ApiException(0, "No forecast data") }
        let upcoming = hours.filter { $0.0.timeMillis >= now - 3_600_000 }
        let first = upcoming.first ?? firstOfAll
        // Tomorrow at 07 (this minute's seconds kept, as on Android).
        let nowDate = Date(timeIntervalSince1970: Double(now) / 1000)
        var target = now
        if let next = calendar.date(byAdding: .day, value: 1, to: nowDate) {
            var c = calendar.dateComponents([.year, .month, .day, .second, .nanosecond], from: next)
            c.hour = 7
            c.minute = 0
            if let d = calendar.date(from: c) { target = Int64((d.timeIntervalSince1970 * 1000).rounded()) }
        }
        var tomorrow: Double? = nil
        if let nearest = hours.min(by: { abs($0.0.timeMillis - target) < abs($1.0.timeMillis - target) }), abs(nearest.0.timeMillis - target) < 3 * 3_600_000 {
            tomorrow = nearest.0.tempC
        }
        return Weather(tempC: first.0.tempC, windMs: first.1, symbol: first.0.symbol, hours: Array(upcoming.map { $0.0 }.prefix(12)), tomorrowMorningC: tomorrow)
    }

    static func describe(_ symbol: String) -> String {
        if symbol.hasPrefix("clearsky") { return "Clear" }
        if symbol.hasPrefix("fair") { return "Fair" }
        if symbol.hasPrefix("partlycloudy") { return "Partly cloudy" }
        if symbol.hasPrefix("cloudy") { return "Cloudy" }
        if symbol.hasPrefix("fog") { return "Fog" }
        if symbol.contains("thunder") { return "Thunder" }
        if symbol.contains("sleet") { return "Sleet" }
        if symbol.contains("snow") { return "Snow" }
        if symbol.contains("rain") { return "Rain" }
        return "Cloudy"
    }

    static func kind(_ symbol: String) -> String {
        if symbol.contains("snow") || symbol.contains("sleet") { return "snow" }
        if symbol.contains("rain") || symbol.contains("thunder") { return "rain" }
        if symbol.hasPrefix("clearsky") || symbol.hasPrefix("fair") { return "sun" }
        return "cloud"
    }
}

// MARK: Chargers and fuel stations: OpenStreetMap via Overpass (free, no key)

struct Charger: Equatable, Identifiable {
    var id: String
    var name: String
    var lat: Double
    var lon: Double
    var maxKw: Double
    var points: Int
    var address: String
    var distanceM: Int?

    func toJson() -> JSONObject {
        let j = JSONObject()
        j.put("id", id)
        j.put("name", name)
        j.put("lat", lat)
        j.put("lon", lon)
        j.put("kw", maxKw)
        j.put("points", points)
        j.put("address", address)
        return j
    }

    static func fromJson(_ j: JSONObject) -> Charger {
        Charger(id: j.optString("id"), name: j.optString("name"), lat: j.optDouble("lat"), lon: j.optDouble("lon"),
                maxKw: j.optDouble("kw", 0.0), points: j.optInt("points"), address: j.optString("address"), distanceM: nil)
    }
}

/** All the free charger servers are busy right now. */
struct BusyException: Error, LocalizedError {
    var errorDescription: String? { "The free charger servers are busy right now" }
}

/// France's national list of public chargers (IRVE, data.gouv.fr, through the ODRE open-data API: free, no key,
/// Licence Ouverte). Each row is one charge point; the rows of a station share `id_station_itinerance`.
/// Same as the Android app.
enum IrveChargers {
    private static let url = "https://odre.opendatasoft.com/api/explore/v2.1/catalog/datasets/bornes-irve/exports/json"

    /** Mainland France and Corsica (near the borders the list holds only the French side). */
    static func covers(_ lat: Double, _ lon: Double) -> Bool {
        (lat >= 42.33 && lat <= 51.09 && lon >= -4.8 && lon <= 8.23) || (lat >= 41.33 && lat <= 43.03 && lon >= 8.53 && lon <= 9.57)
    }

    static func near(_ lat: Double, _ lon: Double, radiusM: Int, limit: Int) async throws -> [Charger] {
        let dLat = Double(radiusM) / 111_320.0
        let dLon = Double(radiusM) / (111_320.0 * max(cos(lat * .pi / 180), 0.2))
        let found = try await rows(lat - dLat, lon - dLon, lat + dLat, lon + dLon)
        return parse(found, lat, lon, radiusM: radiusM, limit: limit)
    }

    /** The stations inside a box of the map (south, west, north, east), nearest to its middle first. */
    static func inBox(_ south: Double, _ west: Double, _ north: Double, _ east: Double, limit: Int) async throws -> [Charger] {
        let found = try await rows(south, west, north, east)
        return parse(found, (south + north) / 2, (west + east) / 2, radiusM: Int.max, limit: limit)
    }

    private static func rows(_ south: Double, _ west: Double, _ north: Double, _ east: Double) async throws -> JSONArray {
        func f(_ v: Double) -> String { String(format: "%.5f", locale: Locale(identifier: "en_US_POSIX"), v) }
        let whereText = "consolidated_latitude >= \(f(south)) and consolidated_latitude <= \(f(north)) and " +
            "consolidated_longitude >= \(f(west)) and consolidated_longitude <= \(f(east))"
        let select = "id_station_itinerance,nom_station,nom_enseigne,nom_operateur,adresse_station,consolidated_latitude,consolidated_longitude,puissance_nominale,nbre_pdc"
        func q(_ s: String) -> String { urlEncode(s).replacingOccurrences(of: "+", with: "%20") }
        var req = try Http.request(url + "?select=" + q(select) + "&where=" + q(whereText) + "&limit=4000", headers: [("User-Agent", Http.contactAgent)])
        req.timeoutInterval = 12
        let text = try await Http.text(req)
        return try JSONArray(text)
    }

    static func parse(_ rows: JSONArray, _ lat: Double, _ lon: Double, radiusM: Int, limit: Int) -> [Charger] {
        struct St { var id: String; var name: String; var lat: Double; var lon: Double; var kw: Double; var pts: Int; var declared: Int; var address: String }
        func text(_ r: JSONObject, _ key: String) -> String {
            let s = r.optString(key).trimmingCharacters(in: .whitespaces)
            return s == "null" ? "" : s
        }
        var order: [String] = []
        var byId: [String: St] = [:]
        for r in rows.objects() {
            let la = r.optDouble("consolidated_latitude")
            let lo = r.optDouble("consolidated_longitude")
            if la.isNaN || lo.isNaN { continue }
            var id = text(r, "id_station_itinerance")
            if id.isEmpty { id = String(format: "%.5f,%.5f", locale: Locale(identifier: "en_US_POSIX"), la, lo) }
            var kw = r.optDouble("puissance_nominale", 0)
            if kw.isNaN { kw = 0 }
            if kw > 1000 { kw /= 1000 }   // some stations give watts
            if byId[id] == nil {
                let name = ["nom_enseigne", "nom_operateur", "nom_station"].map { text(r, $0) }.first { !$0.isEmpty } ?? "Charging station"
                byId[id] = St(id: id, name: name, lat: la, lon: lo, kw: 0, pts: 0, declared: 0, address: text(r, "adresse_station"))
                order.append(id)
            }
            byId[id]!.pts += 1
            byId[id]!.kw = max(byId[id]!.kw, kw)
            byId[id]!.declared = max(byId[id]!.declared, r.optInt("nbre_pdc", 0))
        }
        let cosLat = cos(lat * .pi / 180)
        let near: [(St, Double)] = order.compactMap { id in
            guard let s = byId[id] else { return nil }
            let dy = (s.lat - lat) * 111_320.0
            let dx = (s.lon - lon) * 111_320.0 * cosLat
            let d = (dx * dx + dy * dy).squareRoot()
            return d <= Double(radiusM) ? (s, d) : nil
        }
        let sorted = near.enumerated().sorted { $0.element.1 != $1.element.1 ? $0.element.1 < $1.element.1 : $0.offset < $1.offset }.map { $0.element.0 }
        return sorted.prefix(limit).map { s in
            Charger(id: "irve-" + s.id, name: s.name, lat: s.lat, lon: s.lon, maxKw: s.kw, points: max(s.pts, s.declared), address: s.address, distanceM: nil)
        }
    }
}

enum OsmChargers {
    /** Free public Overpass servers, tried in order — the main one is often busy (HTTP 429). */
    private static let endpoints = [
        "https://overpass-api.de/api/interpreter",
        "https://overpass.private.coffee/api/interpreter",
        "https://overpass.kumi.systems/api/interpreter",
        "https://maps.mail.ru/osm/tools/overpass/api/interpreter",
    ]

    /// Asks the servers one after the other until one answers with chargers. A server that refuses, is busy, can't
    /// be reached or gave up on the search (an answer with a remark and no places) is skipped.
    static func near(_ lat: Double, _ lon: Double, radiusM: Int = 12000, limit: Int = 80, amenity: String = "charging_station") async throws -> [Charger] {
        // In France the national charger list (IRVE) is asked first; when it fails or finds nothing, OpenStreetMap.
        if amenity == "charging_station" && IrveChargers.covers(lat, lon) {
            do {
                let list = try await IrveChargers.near(lat, lon, radiusM: radiusM, limit: limit)
                if !list.isEmpty { return list }
            } catch is CancellationError {
                throw CancellationError()
            } catch {}
        }
        var networkOnly = true
        var last: Error? = nil
        // An empty answer only counts when no other server finds anything.
        var emptySeen = false
        for url in endpoints {
            do {
                let found = try await query(url, lat, lon, radiusM, limit, amenity)
                if !found.isEmpty { return found }
                emptySeen = true
                networkOnly = false
            } catch let e as URLError {
                if e.code == .cancelled { throw e }
                last = e
            } catch is CancellationError {
                throw CancellationError()
            } catch {
                networkOnly = false
                last = error
            }
        }
        if emptySeen { return [] }
        // Every try failed because there was no connection: say so; otherwise the servers are busy.
        if networkOnly, let e = last { throw e }
        throw BusyException()
    }

    /// Chargers inside a box of the map (south, west, north, east), for the part of the map on show. In France the
    /// national list (IRVE) is asked first, as in `near`. Same as the Android app.
    static func inBox(_ south: Double, _ west: Double, _ north: Double, _ east: Double, limit: Int = 500) async throws -> [Charger] {
        if IrveChargers.covers((south + north) / 2, (west + east) / 2) {
            do {
                let list = try await IrveChargers.inBox(south, west, north, east, limit: limit)
                if !list.isEmpty { return list }
            } catch is CancellationError {
                throw CancellationError()
            } catch {}
        }
        func f(_ v: Double) -> String { String(format: "%.5f", locale: Locale(identifier: "en_US_POSIX"), v) }
        let b = "\(f(south)),\(f(west)),\(f(north)),\(f(east))"
        let q = "[out:json][timeout:25];(" +
            "node[\"amenity\"=\"charging_station\"](\(b));" +
            "way[\"amenity\"=\"charging_station\"](\(b));" +
            ");out center \(limit);"
        let j = try await raw(q)
        return parse(j, "charging_station")
    }

    /** Any Overpass query, answered by the first server that isn't busy. */
    static func raw(_ q: String) async throws -> JSONObject {
        var last: Error? = nil
        for url in endpoints {
            do {
                let req = try Http.request(url, method: "POST", headers: [("User-Agent", Http.userAgent), ("Content-Type", "application/x-www-form-urlencoded")],
                                           body: Data(("data=" + urlEncode(q)).utf8))
                // A server can answer "OK" with an error ("your queries are banned") and no list: ask the next one.
                if case .object(let j)? = try await Http.json(req), !j.has("error"), j.optJSONArray("elements") != nil { return j }
                last = BusyException()
            } catch let e as ApiException {
                last = e
                if e.code != 429 && e.code < 500 { throw e }
            } catch let e as URLError {
                if e.code == .cancelled { throw e }
                last = e
            }
        }
        if let e = last, !(e is ApiException) { throw e }
        throw BusyException()
    }

    private static let number = try! NSRegularExpression(pattern: "([0-9]+(?:[.,][0-9]+)?)")

    /** The biggest number in a text ("22 kW;50 kW" lists several outputs: the biggest counts), or nil. */
    static func maxNumber(_ v: String) -> Double? {
        let ns = v as NSString
        return number.matches(in: v, options: [], range: NSRange(location: 0, length: ns.length))
            .compactMap { Double(ns.substring(with: $0.range(at: 1)).replacingOccurrences(of: ",", with: ".")) }.max()
    }

    /** The first number in a text ("50 kW", "22,5"), or nil. */
    static func firstNumber(_ v: String) -> Double? {
        let ns = v as NSString
        guard let m = number.firstMatch(in: v, options: [], range: NSRange(location: 0, length: ns.length)) else { return nil }
        return Double(ns.substring(with: m.range(at: 1)).replacingOccurrences(of: ",", with: "."))
    }

    private static func query(_ endpoint: String, _ lat: Double, _ lon: Double, _ radiusM: Int, _ limit: Int, _ amenity: String) async throws -> [Charger] {
        let la = JSONValue.javaDouble(lat)
        let lo = JSONValue.javaDouble(lon)
        let q = "[out:json][timeout:25];(" +
            "node[\"amenity\"=\"\(amenity)\"](around:\(radiusM),\(la),\(lo));" +
            "way[\"amenity\"=\"\(amenity)\"](around:\(radiusM),\(la),\(lo));" +
            ");out center \(limit);"
        let req = try Http.request(endpoint, method: "POST", headers: [("User-Agent", Http.userAgent), ("Content-Type", "application/x-www-form-urlencoded")],
                                   body: Data(("data=" + urlEncode(q)).utf8))
        guard case .object(let j)? = try await Http.json(req) else { throw BusyException() }
        // A server can answer "OK" with an error ("your queries are banned") and no list at all.
        if j.has("error") || j.optJSONArray("elements") == nil { throw BusyException() }
        // A server that ran out of time answers "OK" with a remark and no data.
        if !j.optString("remark").allSatisfy({ $0.isWhitespace }) && (j.optJSONArray("elements")?.length() ?? 0) == 0 { throw BusyException() }
        return parse(j, amenity)
    }

    /** Reads an Overpass answer into chargers (or fuel stations). */
    static func parse(_ j: JSONObject, _ amenity: String) -> [Charger] {
        var out: [Charger] = []
        for e in j.optJSONArray("elements")?.objects() ?? [] {
            guard let la = e.has("lat") ? e.optDouble("lat") : e.optJSONObject("center")?.optDouble("lat"),
                  let lo = e.has("lon") ? e.optDouble("lon") : e.optJSONObject("center")?.optDouble("lon") else { continue }
            let t = e.optJSONObject("tags") ?? JSONObject()
            var maxKw = 0.0
            for k in t.keys() where k.hasSuffix(":output") || k == "maxpower" || k == "charging_station:output" {
                let v = t.optString(k).lowercased()
                guard let num = maxNumber(v) else { continue }
                var kw = num
                if v.contains("mw") { kw = num * 1000 }
                else if v.contains("kw") { kw = num }
                else if num > 1000 { kw = num / 1000 }   // plain watts
                if kw > maxKw { maxKw = kw }
            }
            let name = ["name", "operator", "brand", "network"].map { t.optString($0) }.first { !$0.allSatisfy({ $0.isWhitespace }) }
                ?? (amenity == "fuel" ? "Fuel station" : "Charging station")
            let address = [t.optString("addr:street"), t.optString("addr:housenumber"), t.optString("addr:city")]
                .filter { !$0.allSatisfy({ $0.isWhitespace }) }.joined(separator: " ")
            out.append(Charger(id: "osm-\(e.optString("type"))-\(e.optLong("id"))", name: name, lat: la, lon: lo, maxKw: maxKw,
                               points: Int(t.optString("capacity")) ?? 0, address: address, distanceM: nil))
        }
        return out
    }
}

// MARK: Addresses: OpenStreetMap Nominatim (free)

enum Geocoder {
    /** "Street 12, City" for a position. */
    static func reverse(_ lat: Double, _ lon: Double) async throws -> String? {
        let url = "https://nominatim.openstreetmap.org/reverse?format=jsonv2&zoom=18&addressdetails=1&lat=\(JSONValue.javaDouble(lat))&lon=\(JSONValue.javaDouble(lon))"
        let j = try JSONObject(try await Http.text(try Http.request(url, headers: [("User-Agent", Http.contactAgent)])))
        return address(j)
    }

    static func address(_ j: JSONObject) -> String? {
        func blank(_ s: String) -> Bool { s.allSatisfy({ $0.isWhitespace }) }
        let display = j.optString("display_name")
        guard let a = j.optJSONObject("address") else { return blank(display) ? nil : display }
        let street = [a.optString("road"), a.optString("house_number")].filter { !blank($0) }.joined(separator: " ")
        let city = ["city", "town", "village", "municipality", "suburb"].map { a.optString($0) }.first { !blank($0) } ?? ""
        let out = [street, city].filter { !blank($0) }.joined(separator: ", ")
        return blank(out) ? display : out
    }

    /** Address → coordinates. */
    static func find(_ address: String) async throws -> (Double, Double)? {
        let url = "https://nominatim.openstreetmap.org/search?format=jsonv2&limit=1&q=" + urlEncode(address)
        let a = try JSONArray(try await Http.text(try Http.request(url, headers: [("User-Agent", Http.contactAgent)])))
        guard let first = a.optJSONObject(0), let lat = JSONValue.javaParseDouble(first.optString("lat")), let lon = JSONValue.javaParseDouble(first.optString("lon")) else { return nil }
        return (lat, lon)
    }
}

/** Hourly outside temperatures back in time (Open-Meteo: free, no key), for the Reports tab. */
enum TempHistory {
    private static func url(_ base: String, _ lat: Double, _ lon: Double, _ extra: String) -> String {
        base + "?latitude=" + Fmt.fixed(lat, 2) + "&longitude=" + Fmt.fixed(lon, 2) + "&hourly=temperature_2m&timeformat=unixtime" + extra
    }

    /** The answer's hours (epoch hour → °C). */
    static func parse(_ j: JSONObject, into out: inout [Int64: Double]) {
        guard let h = j.optJSONObject("hourly"), let t = h.optJSONArray("time"), let v = h.optJSONArray("temperature_2m") else { return }
        for i in 0..<min(t.length(), v.length()) {
            let temp = v.optDouble(i, Double.nan)
            if !temp.isNaN { out[t.optLong(i) / 3600] = temp }
        }
    }

    private static func get(_ url: String) async throws -> JSONObject? {
        if case .object(let j)? = try await Http.json(try Http.request(url, headers: [("User-Agent", Http.contactAgent)])) { return j }
        return nil
    }

    /// Every hour from `fromMs` until now, near a place (the position is rounded to about 1 km): epoch hour → °C.
    /// The last three months come from the forecast service's own history; anything older from the weather archive.
    static func load(_ lat: Double, _ lon: Double, _ fromMs: Int64) async throws -> [Int64: Double] {
        var out: [Int64: Double] = [:]
        let now = nowMillis()
        let days = min(max((now - fromMs) / 86_400_000 + 2, 1), 3650)
        if let j = try await get(url("https://api.open-meteo.com/v1/forecast", lat, lon, "&forecast_days=1&past_days=\(min(days, 92))")) { parse(j, into: &out) }
        if days > 92 {
            let day = DateFormatter()
            day.locale = Locale(identifier: "en_US_POSIX")
            day.timeZone = TimeZone(identifier: "UTC")
            day.dateFormat = "yyyy-MM-dd"
            func date(_ ms: Int64) -> String { day.string(from: Date(timeIntervalSince1970: Double(ms) / 1000)) }
            let extra = "&start_date=" + date(fromMs - 86_400_000) + "&end_date=" + date(now - 90 * 86_400_000)
            if let older = try? await get(url("https://archive-api.open-meteo.com/v1/archive", lat, lon, extra)) {
                // The newer source wins where they overlap.
                var merged: [Int64: Double] = [:]
                parse(older, into: &merged)
                for (k, v) in out { merged[k] = v }
                out = merged
            }
        }
        return out
    }
}

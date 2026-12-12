import Foundation

/// Trips the user deleted or corrected by hand, by trip id. Peugeot's server now and then sends a trip with a wrong
/// time (a 2 km drive lasting 264 hours) or two drives merged into one; the server keeps sending it, so the change is
/// kept here and laid over every list of trips, whatever it came from (the server, the history kept on the phone, an
/// import, or the car's own reports). The same rules are in the Android app (model/TripEdits.kt).
struct TripEdits {
    /// A trip's corrected values; nil keeps the trip's own.
    struct Edit: Equatable {
        var start: Int64? = nil
        var end: Int64? = nil
        var km: Double? = nil
        var kwh: Double? = nil

        func toJson() -> JSONObject {
            JSONObject().put("start", start).put("end", end).put("km", km).put("kwh", kwh)
        }
    }

    var deleted: [String] = []
    var edits: [String: Edit] = [:]

    init(_ json: String?) {
        guard let text = json, !text.isEmpty, let j = try? JSONObject(text) else { return }
        if let a = j.optJSONArray("deleted") {
            for i in 0..<a.length() {
                let id = a.optString(i)
                if !id.isEmpty && !deleted.contains(id) { deleted.append(id) }
            }
        }
        if let o = j.optJSONObject("edits") {
            for id in o.keys() {
                guard let e = o.optJSONObject(id) else { continue }
                func num(_ k: String) -> Double? {
                    guard e.has(k), !e.isNull(k) else { return nil }
                    let v = e.optDouble(k)
                    return v.isNaN ? nil : v
                }
                edits[id] = Edit(start: num("start").map { Int64($0) }, end: num("end").map { Int64($0) }, km: num("km"), kwh: num("kwh"))
            }
        }
    }

    func toJson() -> String {
        let o = JSONObject()
        for id in edits.keys.sorted() { o.put(id, edits[id]!.toJson()) }
        return JSONObject().put("deleted", JSONArray(deleted)).put("edits", o).toString()
    }

    var isEmpty: Bool { deleted.isEmpty && edits.isEmpty }

    /// The list with the deleted trips left out and the corrected ones changed.
    func apply(_ list: [Trip]) -> [Trip] {
        if isEmpty { return list }
        let gone = Set(deleted)
        return list.filter { !gone.contains($0.id) }.map { t in edits[t.id].map { TripEdits.apply(t, $0) } ?? t }
    }

    /// One trip with its corrections; duration, average speed and consumption follow from the new values.
    static func apply(_ t: Trip, _ e: Edit) -> Trip {
        var out = t
        let start = e.start ?? t.startMillis
        let end = e.end ?? t.endMillis
        let km = e.km ?? t.distanceKm
        let kwh = e.kwh ?? t.kwh
        var sec = t.durationSec
        if let a = start, let b = end, b >= a { sec = Double(b - a) / 1000 }
        let timeChanged = e.start != nil || e.end != nil
        var speed = t.avgSpeedKmh
        if timeChanged || e.km != nil, let s = sec, s >= 60, km > 0 { speed = km / (s / 3600) }
        var avg = t.avgKwhPer100
        if e.kwh != nil {
            avg = (kwh ?? 0) > 0 && km > 0 ? kwh! / km * 100 : nil
        } else if e.km != nil, let k = kwh, k > 0, km > 0 {
            avg = k / km * 100
        }
        out.startMillis = start
        out.endMillis = end
        out.distanceKm = km
        out.durationSec = sec
        out.avgSpeedKmh = speed
        out.kwh = kwh
        out.avgKwhPer100 = avg
        if e.kwh != nil { out.energyEstimated = false }
        return out
    }
}

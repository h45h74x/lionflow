import Foundation

/// Peugeot's server only keeps about the last two months of trips. When the user turns on "Keep trip history on this
/// phone", every trip LionFlow downloads is also saved here, exactly as the server sent it, one file per car. Next
/// time the saved trips are added to what the server still has, so the history grows instead of falling off after two
/// months. A port of the Android app's data/TripHistory.kt.
enum TripHistory {
    private static let lock = NSLock()

    private static func dir(_ files: URL) -> URL { files.appendingPathComponent("trip-history", isDirectory: true) }
    private static func file(_ files: URL, _ vin: String) -> URL {
        let name = vin.filter { $0.isLetter || $0.isNumber }
        return dir(files).appendingPathComponent((name.isEmpty ? "car" : name) + ".json")
    }

    private static func read(_ f: URL) -> [JSONObject] {
        guard let text = try? String(contentsOf: f, encoding: .utf8), let a = try? JSONArray(text) else { return [] }
        return a.objects()
    }

    /** The saved trips for this car, plus `fresh` from the server (the server's copy wins), saved back and returned. */
    static func merge(_ files: URL, _ vin: String, _ fresh: [JSONObject]) -> [JSONObject] {
        lock.lock(); defer { lock.unlock() }
        let f = file(files, vin)
        let all = mergeRaw(read(f), fresh)
        try? FileManager.default.createDirectory(at: dir(files), withIntermediateDirectories: true)
        let out = JSONArray()
        for t in all { out.put(t) }
        try? out.toString().write(to: f, atomically: true, encoding: .utf8)
        return all
    }

    /** How many trips are saved, all cars together. */
    static func count(_ files: URL) -> Int {
        let list = (try? FileManager.default.contentsOfDirectory(at: dir(files), includingPropertiesForKeys: nil)) ?? []
        return list.filter { $0.pathExtension == "json" }.reduce(0) { $0 + read($1).count }
    }

    static func clear(_ files: URL) { try? FileManager.default.removeItem(at: dir(files)) }

    /** Saved and fresh trips by id; a fresh copy replaces a saved one. Trips without an id aren't kept. */
    static func mergeRaw(_ saved: [JSONObject], _ fresh: [JSONObject]) -> [JSONObject] {
        var order: [String] = []
        var byId: [String: JSONObject] = [:]
        for t in saved + fresh {
            let id = t.optString("id")
            if id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { continue }
            if byId[id] == nil { order.append(id) }
            byId[id] = t
        }
        return order.compactMap { byId[$0] }
    }
}

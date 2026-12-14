import Foundation

/// Everything the app keeps on this phone in one file, to bring it back after a reinstall or on a new phone: the same
/// idea as the Android app's backup (Backup.kt), as one JSON file `{mark, version, settings, values, files}`.
///
/// Left out on purpose, as on Android: the sign-in (it stays in this phone's Keychain), the garage door's passwords,
/// demo mode, and values that only matter right now (`notifySnapshot`, `lastRefresh`).
enum Backup {
    static let mark = "LionFlow backup"
    static let version = 1
    static let fileName = "lionflow-backup.json"

    /// The app's own values, by the name they are saved under (see SettingsStore and Planner).
    static let keys: Set<String> = [
        "serviceHistory", "tripTags", "tripEdits", "importedTrips", "pendingPrograms", "accounts", "activeAccount",
        "planMin", "planTarget", "planSaved", "planRecent",
    ]
    /// And everything whose name starts with one of these: each car's name, mild-hybrid answer, "seen plugged in"
    /// and photo; the charging log and what else is kept per car in the same store ("log."); the garage door's
    /// set-up, without its password.
    static let prefixes = ["carName_", "mildHybridOverride_", "plugInSeen_", "photo_", "log.", "garageDoor.", "garageDoor2."]
    /** The sign-in's own list of accounts: a phone that is signed in keeps its own. */
    static let accountKeys: Set<String> = ["accounts", "activeAccount"]
    /** Settings that belong to the account signed in on this phone: kept on a phone that is signed in. */
    static let accountSettings = ["brand", "country"]

    static func owned(_ key: String) -> Bool { keys.contains(key) || prefixes.contains { key.hasPrefix($0) } }

    enum Problem: Error, Equatable {
        /** Not a LionFlow backup, or a damaged one. */
        case notBackup
        /** Made by a newer LionFlow than this one. */
        case newer
    }

    /** A backup that has been read and checked: nothing in it is written anywhere yet. */
    struct Contents {
        var made: Int64
        var settings: JSONObject
        /** Only texts and yes/no values. */
        var values: [String: JSONValue]
        /** Path inside the app's files folder → the file. */
        var files: [String: Data]
        /** The cars of the accounts signed in when the backup was made. */
        var cars: [String]
    }

    // MARK: Making one

    /** The whole backup as JSON text. `cars`: the cars of the accounts signed in now. */
    static func export(_ defaults: UserDefaults, filesDir: URL, cars: [String], now: Int64 = nowMillis()) -> String {
        let j = JSONObject()
        j.put("mark", mark)
        j.put("version", version)
        j.put("made", now)
        j.put("cars", JSONArray(cars))
        j.put("settings", defaults.string(forKey: "settings").flatMap { try? JSONObject($0) } ?? JSONObject())
        let values = JSONObject()
        for key in defaults.dictionaryRepresentation().keys.sorted() where owned(key) {
            if key.hasPrefix("plugInSeen_") {
                values.put(key, defaults.bool(forKey: key))
            } else if let text = defaults.object(forKey: key) as? String {
                values.put(key, text)
            }
        }
        j.put("values", values)
        let files = JSONObject()
        let fm = FileManager.default
        let history = filesDir.appendingPathComponent("trip-history", isDirectory: true)
        let saved = ((try? fm.contentsOfDirectory(at: history, includingPropertiesForKeys: nil)) ?? [])
            .filter { $0.pathExtension == "json" }
            .sorted { $0.lastPathComponent < $1.lastPathComponent }
        for f in saved {
            if let data = try? Data(contentsOf: f) { files.put("trip-history/" + f.lastPathComponent, data.base64EncodedString()) }
        }
        // The car photos: their file names are kept in the values (photo_<vin>), the files in the app's folder.
        for key in values.keys() where key.hasPrefix("photo_") {
            let name = (values.optString(key) as NSString).lastPathComponent
            if !safePath(name) || files.has(name) { continue }
            if let data = try? Data(contentsOf: filesDir.appendingPathComponent(name)) { files.put(name, data.base64EncodedString()) }
        }
        j.put("files", files)
        return j.toString()
    }

    // MARK: Reading one

    /// Reads and checks the whole file before anything is written: a file that isn't a LionFlow backup, is damaged,
    /// or comes from a newer LionFlow is turned down.
    static func read(_ data: Data) throws -> Contents {
        guard let text = String(data: data, encoding: .utf8), let j = try? JSONObject(text), j.optString("mark") == mark,
              let v = j.opt("version")?.asInt, v >= 1 else { throw Problem.notBackup }
        if v > version { throw Problem.newer }
        guard let settings = j.optJSONObject("settings"), let vals = j.optJSONObject("values"), let fs = j.optJSONObject("files") else {
            throw Problem.notBackup
        }
        var values: [String: JSONValue] = [:]
        for key in vals.keys() where owned(key) {
            switch vals.opt(key) {
            case .some(.string(let s)): values[key] = .string(s)
            case .some(.bool(let b)): values[key] = .bool(b)
            default: throw Problem.notBackup
            }
        }
        var files: [String: Data] = [:]
        for path in fs.keys() {
            guard safePath(path), case .some(.string(let b64)) = fs.opt(path), let d = Data(base64Encoded: b64) else { throw Problem.notBackup }
            files[path] = d
        }
        let cars = j.optJSONArray("cars")?.strings() ?? []
        return Contents(made: j.optLong("made", 0), settings: settings, values: values, files: files, cars: cars)
    }

    /// Only the files a backup can have: the saved trips (`trip-history/<car>.json`) and the car photos
    /// (`car_photo_<vin>.jpg`). Nothing outside the app's folder.
    static func safePath(_ path: String) -> Bool {
        let parts = path.components(separatedBy: "/")
        func ok(_ name: String) -> Bool { !name.isEmpty && name != "." && name != ".." && !name.contains("\\") }
        if parts.count == 2 { return parts[0] == "trip-history" && ok(parts[1]) && parts[1].hasSuffix(".json") }
        return parts.count == 1 && ok(parts[0]) && parts[0].hasPrefix("car_photo_")
    }

    // MARK: Putting one back

    /// Writes a backup that `read` accepted. The app's values the backup doesn't have are removed, so the data ends
    /// up as it was in the backup. `keepAccounts`: this phone is signed in, so its own account list and the
    /// account's brand and country stay. A garage door set up here stays when the backup has none (its password
    /// is only on this phone).
    static func write(_ c: Contents, _ defaults: UserDefaults, filesDir: URL, keepAccounts: Bool) {
        // Each door on its own: a door set up here stays when the backup has none.
        let garageInBackup = c.values.keys.contains { $0.hasPrefix("garageDoor.") }
        let garage2InBackup = c.values.keys.contains { $0.hasPrefix("garageDoor2.") }
        for key in defaults.dictionaryRepresentation().keys where owned(key) && c.values[key] == nil {
            if keepAccounts && accountKeys.contains(key) { continue }
            if !garageInBackup && key.hasPrefix("garageDoor.") { continue }
            if !garage2InBackup && key.hasPrefix("garageDoor2.") { continue }
            defaults.removeObject(forKey: key)
        }
        for (key, value) in c.values {
            if keepAccounts && accountKeys.contains(key) { continue }
            switch value {
            case .string(let s): defaults.set(s, forKey: key)
            case .bool(let b): defaults.set(b, forKey: key)
            default: break
            }
        }
        let settings = (try? JSONObject(c.settings.toString())) ?? JSONObject()
        if keepAccounts, let now = defaults.string(forKey: "settings").flatMap({ try? JSONObject($0) }) {
            for key in accountSettings {
                if let v = now.opt(key) { settings.put(key, v) } else { settings.remove(key) }
            }
        }
        defaults.set(settings.toString(), forKey: "settings")

        let fm = FileManager.default
        try? fm.removeItem(at: filesDir.appendingPathComponent("trip-history", isDirectory: true))
        for (path, data) in c.files.sorted(by: { $0.key < $1.key }) {
            let dest = filesDir.appendingPathComponent(path)
            try? fm.createDirectory(at: dest.deletingLastPathComponent(), withIntermediateDirectories: true)
            try? data.write(to: dest, options: .atomic)
        }
    }
}

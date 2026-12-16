import Foundation

/// The 12 V battery as the car shares it: volts on most cars, a level (%) on some.
///
/// Every wake-up uses a little of this battery, and a car that sits for days can drain it far enough that it won't
/// start. So the app's own wake-ups (on open, before a command) are skipped while the last reading is low. What the
/// user asks for directly (a command, the refresh button) still goes through.
enum Battery12 {
    /// Below this a parked car's 12 V battery is getting weak; waking it again only makes it worse.
    static let lowVolts = 12.0
    static let lowPercent = 40.0
    private static let key = "battery12.v"

    /// The reading in a status, or nil when the car doesn't share it (some cars send 0 then: not a reading).
    static func reading(_ raw: JSONObject) -> Double? {
        guard let b = raw.optJSONObject("battery"), b.has("voltage"), !b.isNull("voltage") else { return nil }
        let v = b.optDouble("voltage")
        return v.isNaN || v < 5 ? nil : v
    }

    /// The reading as a level in %: as is when the car sends a level, else from the volts of a resting lead-acid
    /// battery (11.8 V empty, 12.6 V full; more while the car runs and charges it counts as full).
    static func percent(_ v: Double) -> Int { v > 30 ? min(100, max(0, v.roundToInt)) : min(100, max(0, ((v - 11.8) / 0.8 * 100).roundToInt)) }

    static func label(_ v: Double) -> String { v > 30 ? "\(v.roundToInt) %" : Fmt.fixed(v, 1) + " V" }

    /// Values under 5 V (or 0 %) are "no reading" on some cars, not a flat battery.
    static func isLow(_ v: Double) -> Bool { v > 30 ? v < lowPercent : (v >= 5 && v < lowVolts) }

    /// Remembers the newest reading, also across restarts.
    static func note(_ raw: JSONObject, _ defaults: UserDefaults = .standard) {
        guard let v = reading(raw), v.isFinite, v > 0 else { return }
        defaults.set(v, forKey: key)
    }

    /// The last reading when it is low, else nil.
    static func lowNow(_ defaults: UserDefaults = .standard) -> Double? {
        guard defaults.object(forKey: key) != nil else { return nil }
        let v = defaults.double(forKey: key)
        return isLow(v) ? v : nil
    }
}

import Foundation

/// How recent the car's last report to the carmaker's server is, shown as a coloured dot next to "Updated …".
/// The same rules as the Android app's CarLink.
enum CarLink {
    enum Level { case fresh, old, lost }

    /// Nil when there is nothing to say (no report yet, or the carmaker sends no live data for this model).
    static func level(updatedAt: Int64?, now: Int64, moving: Bool, unreachable: Bool, statusMissing: Bool) -> Level? {
        if statusMissing { return nil }
        if unreachable { return .lost }
        guard let at = updatedAt, at > 0 else { return nil }
        let age = now - at
        if moving || age < hour { return .fresh }
        if age < day { return .old }
        return .lost
    }

    static func label(_ l: Level) -> String {
        switch l {
        case .fresh: return "Car connection: up to date"
        case .old: return "Car connection: last data over an hour old"
        case .lost: return "Car connection: no recent data"
        }
    }

    private static let hour: Int64 = 3_600_000
    private static let day: Int64 = 24 * 3_600_000
}

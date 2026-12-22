import Foundation

/// The span of time the reports cover: everything, a set period, or two dates the user picks.
enum ReportPeriod {
    static let all = "all"
    static let last30 = "30d"
    static let thisMonth = "month"
    static let lastMonth = "lastMonth"
    static let thisYear = "year"
    static let lastYear = "lastYear"
    static let custom = "custom"

    /// The choices in the order they are offered, with their (translatable) names.
    static let choices: [(String, String)] = [
        (all, "All"), (last30, "Last 30 days"), (thisMonth, "This month"), (lastMonth, "Last month"),
        (thisYear, "This year"), (lastYear, "Last year"), (custom, "Pick dates"),
    ]

    private static let day: Int64 = 86_400_000

    /// The span as [from, until) in millis, or nil for everything. For `custom` it runs from the start of `from`'s
    /// day to the end of `to`'s day (nil when either is missing or they are the wrong way round).
    static func range(_ kind: String, now: Int64, from: Int64? = nil, to: Int64? = nil, zone: TimeZone = .current) -> (Int64, Int64)? {
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = zone
        func date(_ t: Int64) -> Date { Date(timeIntervalSince1970: Double(t) / 1000) }
        func millis(_ d: Date) -> Int64 { Int64((d.timeIntervalSince1970 * 1000).rounded()) }
        func startOfMonth(_ t: Int64, back: Int = 0) -> Int64 {
            let c = cal.dateComponents([.year, .month], from: date(t))
            let first = cal.date(from: c) ?? date(t)
            return millis(cal.date(byAdding: .month, value: -back, to: first) ?? first)
        }
        func startOfYear(_ t: Int64, back: Int = 0) -> Int64 {
            let c = cal.dateComponents([.year], from: date(t))
            let first = cal.date(from: c) ?? date(t)
            return millis(cal.date(byAdding: .year, value: -back, to: first) ?? first)
        }
        switch kind {
        case last30: return (now - 30 * day, now + 1)
        case thisMonth: return (startOfMonth(now), now + 1)
        case lastMonth: return (startOfMonth(now, back: 1), startOfMonth(now))
        case thisYear: return (startOfYear(now), now + 1)
        case lastYear: return (startOfYear(now, back: 1), startOfYear(now))
        case custom:
            guard let from = from, let to = to else { return nil }
            let a = millis(cal.startOfDay(for: date(from)))
            let endDay = cal.startOfDay(for: date(to))
            let b = millis(cal.date(byAdding: .day, value: 1, to: endDay) ?? endDay)
            return b <= a ? nil : (a, b)
        default: return nil
        }
    }

    /// Whether `t` lies in `span` (everything when there is no span).
    static func contains(_ span: (Int64, Int64)?, _ t: Int64?) -> Bool {
        guard let span = span else { return true }
        guard let t = t else { return false }
        return t >= span.0 && t < span.1
    }
}

import Foundation

/// "Plug-in reminder": at a time the user picks (e.g. 21:30), a notification if the car isn't plugged in and the
/// battery is below a level. The phone can't check at the exact minute (iOS decides when LionFlow reads the car in
/// the background), so a read up to `windowMin` minutes after that time still counts, and only once for each day.
/// The same rules as Android's PlugInReminder.kt.
enum PlugInReminder {
    static let windowMin = 180

    /// The day (days since 1970, local) whose reminder is due at `nowMin` minutes after midnight on `today`, or nil
    /// when it is not the time for one or it was already sent (`lastDay`). A time just before midnight is still due
    /// shortly after midnight, as that day's reminder.
    static func dueDay(nowMin: Int, today: Int64, at: Int, lastDay: Int64?) -> Int64? {
        let since = ((nowMin - at) % 1440 + 1440) % 1440
        if since > windowMin { return nil }
        let day = nowMin >= at ? today : today - 1
        return lastDay == day ? nil : day
    }

    /// True when the car should be plugged in: an electric or plug-in car, not plugged in, below `belowPct`.
    static func needsPlugging(energyType: String?, plugged: Bool, batteryPct: Double?, belowPct: Int) -> Bool {
        guard energyType != "Fuel", !plugged, let pct = batteryPct else { return false }
        return pct < Double(belowPct)
    }

    /// Days since 1970 in the phone's time zone (like Android's LocalDate.toEpochDay()).
    static func localDay(_ date: Date = Date()) -> Int64 {
        let c = Calendar.current.dateComponents([.year, .month, .day], from: date)
        var utc = Calendar(identifier: .gregorian)
        utc.timeZone = TimeZone(identifier: "UTC")!
        let midnight = utc.date(from: DateComponents(year: c.year, month: c.month, day: c.day)) ?? date
        return Int64((midnight.timeIntervalSince1970 / 86_400).rounded(.down))
    }
}

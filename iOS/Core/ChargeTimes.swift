import Foundation

/// LionFlow's own charging times ("only charge between"): one or two windows, each from a start to an end time in
/// minutes after midnight. A window may run over midnight; a window that starts and ends at the same time is all day.
/// The car itself only knows one scheduled start, so LionFlow sets it to the start of the next window each time it
/// stops charging at the end of one. Same rules as the Android app's ChargeTimes.
enum ChargeTimes {
    /// `days`: `everyDay`, `weekdays` (Monday to Friday) or `weekends`. A window belongs to the day it starts on.
    struct Window: Equatable {
        let from: Int
        let to: Int
        let days: Int
        init(_ from: Int, _ to: Int, _ days: Int = ChargeTimes.everyDay) { self.from = from; self.to = to; self.days = days }
    }

    static let everyDay = 0
    static let weekdays = 1
    static let weekends = 2

    /** The charging times in use (empty when the option is off). */
    static func windows(_ s: AppSettings) -> [Window] {
        guard s.chargeWindowOn else { return [] }
        var w = [Window(s.chargeWindowFrom, s.chargeWindowTo, s.chargeWindowDays)]
        if s.chargeWindow2On { w.append(Window(s.chargeWindow2From, s.chargeWindow2To, s.chargeWindow2Days)) }
        return w
    }

    /** True when a window with `days` is used on `dow` (1 = Monday … 7 = Sunday). */
    static func onDay(_ days: Int, _ dow: Int) -> Bool {
        switch days {
        case weekdays: return (1...5).contains(dow)
        case weekends: return dow >= 6
        default: return true
        }
    }

    private static func shift(_ dow: Int, _ by: Int) -> Int { ((dow - 1 + by) % 7 + 7) % 7 + 1 }

    /** True when `min` on day `dow` (1 = Monday … 7 = Sunday) is inside `w`, counting the days it is used on. */
    static func inside(_ min: Int, _ dow: Int, _ w: Window) -> Bool {
        if w.days == everyDay { return inside(min, w.from, w.to) }
        if w.from == w.to { return onDay(w.days, dow) }
        if w.from < w.to { return onDay(w.days, dow) && min >= w.from && min < w.to }
        return (min >= w.from && onDay(w.days, dow)) || (min < w.to && onDay(w.days, shift(dow, -1)))
    }

    static func inside(_ min: Int, _ dow: Int, _ windows: [Window]) -> Bool { windows.contains { inside(min, dow, $0) } }

    /** Minutes from `min` on day `dow` until `w` next opens on a day it is used on. */
    static func minutesUntilStart(_ min: Int, _ dow: Int, _ w: Window) -> Int {
        let first = minutesUntil(min, w.from)
        for k in 0...7 {
            let d = first + k * 1440
            if onDay(w.days, shift(dow, (min + d) / 1440)) { return d }
        }
        return first
    }

    /** The start of the window that opens next after `min` on day `dow`, counting the days each one is used on. */
    static func nextStart(_ min: Int, _ dow: Int, _ windows: [Window]) -> Int {
        windows.min { minutesUntilStart(min, dow, $0) < minutesUntilStart(min, dow, $1) }?.from ?? 0
    }

    /** As `currentOrNext`, counting the days each window is used on. */
    static func currentOrNext(_ min: Int, _ dow: Int, _ windows: [Window]) -> Window? {
        func left(_ w: Window) -> Int { w.from == w.to ? 1440 : minutesUntil(min, w.to) }
        if let w = windows.filter({ inside(min, dow, $0) }).max(by: { left($0) < left($1) }) { return w }
        return windows.min { minutesUntilStart(min, dow, $0) < minutesUntilStart(min, dow, $1) }
    }

    /** The day of `date`, 1 = Monday … 7 = Sunday, in the phone's time zone. */
    static func dayNow(_ date: Date = Date()) -> Int { (Calendar.current.component(.weekday, from: date) + 5) % 7 + 1 }

    /** True when `min` (minutes after midnight) is inside the window. */
    static func inside(_ min: Int, _ from: Int, _ to: Int) -> Bool {
        if from == to { return true }
        if from < to { return min >= from && min < to }
        return min >= from || min < to
    }

    static func inside(_ min: Int, _ windows: [Window]) -> Bool { windows.contains { inside(min, $0.from, $0.to) } }

    /** Minutes from `min` until `target`, 1...1440 (a time that is now counts as tomorrow's). */
    static func minutesUntil(_ min: Int, _ target: Int) -> Int {
        let d = ((target - min) % 1440 + 1440) % 1440
        return d == 0 ? 1440 : d
    }

    /** The start of the window that opens next after `min`. */
    static func nextStart(_ min: Int, _ windows: [Window]) -> Int {
        windows.min { minutesUntil(min, $0.from) < minutesUntil(min, $1.from) }?.from ?? 0
    }

    /** The window `min` is inside (the one that ends last when two overlap), else the one that opens next. */
    static func currentOrNext(_ min: Int, _ windows: [Window]) -> Window? {
        func left(_ w: Window) -> Int { w.from == w.to ? 1440 : minutesUntil(min, w.to) }
        if let w = windows.filter({ inside(min, $0.from, $0.to) }).max(by: { left($0) < left($1) }) { return w }
        return windows.min { minutesUntil(min, $0.from) < minutesUntil(min, $1.from) }
    }

    /** Minutes after midnight now, in the phone's time zone. */
    static func minutesNow(_ date: Date = Date()) -> Int {
        let c = Calendar.current.dateComponents([.hour, .minute], from: date)
        return (c.hour ?? 0) * 60 + (c.minute ?? 0)
    }
}

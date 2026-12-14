import Foundation

/// LionFlow's own charging times ("only charge between"): one or two windows, each from a start to an end time in
/// minutes after midnight. A window may run over midnight; a window that starts and ends at the same time is all day.
/// The car itself only knows one scheduled start, so LionFlow sets it to the start of the next window each time it
/// stops charging at the end of one. Same rules as the Android app's ChargeTimes.
enum ChargeTimes {
    struct Window: Equatable {
        let from: Int
        let to: Int
        init(_ from: Int, _ to: Int) { self.from = from; self.to = to }
    }

    /** The charging times in use (empty when the option is off). */
    static func windows(_ s: AppSettings) -> [Window] {
        guard s.chargeWindowOn else { return [] }
        var w = [Window(s.chargeWindowFrom, s.chargeWindowTo)]
        if s.chargeWindow2On { w.append(Window(s.chargeWindow2From, s.chargeWindow2To)) }
        return w
    }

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

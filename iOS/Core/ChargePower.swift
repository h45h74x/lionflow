import Foundation

/// Charging power in kW. The car only reports "km of range per hour", so LionFlow works it out:
///  - measured: energy in the battery between two car reports (4–40 min apart) ÷ time between them
///  - estimated (until there are two reports): energy still needed ÷ time left reported by the car
enum ChargePower {
    struct Reading: Equatable {
        var kw: Double
        var measured: Bool
    }

    private static let lock = NSRecursiveLock()
    private static var prefs: KeyValueStore?
    private static var settings: SettingsStore?
    private static var vin = ""
    static var clock: () -> Int64 = { nowMillis() }
    /** The time zone the log lines are written in: the phone's own, unless a test sets another. */
    static var timeZone = TimeZone.current

    private static func k(_ name: String) -> String { vin.isEmpty ? name : "\(name)_\(vin)" }

    static func start(_ store: KeyValueStore, _ s: SettingsStore, _ currentVin: String?) {
        lock.lock()
        prefs = store
        settings = s
        vin = currentVin ?? ""
        lock.unlock()
    }

    static func setVin(_ v: String) { lock.lock(); vin = v; lock.unlock() }
    static func store() -> KeyValueStore? { prefs }
    static func key(_ name: String) -> String { k(name) }

    /// Minutes left and the % they lead to: to LionFlow's limit when one is set and still ahead, otherwise the
    /// car's own time to full.
    static func timeLeft(_ st: VehicleStatus) -> (Int, Int?)? {
        guard let rem = st.remainingMinutes else { return nil }
        if let s = settings?.value, s.chargeLimitOn, let soc = st.batteryPct, soc < Double(s.chargeLimitPct), soc < 100 {
            let m = JSONValue.javaInt(Double(rem) * (Double(s.chargeLimitPct) - soc) / (100 - soc))
            return (max(m, 1), s.chargeLimitPct)
        }
        return (rem, nil)
    }

    static func leftText(_ st: VehicleStatus) -> String? {
        guard let left = timeLeft(st) else { return nil }
        let m = left.0
        return " · \(m / 60) h \(m % 60) min left" + (left.1.map { " to \($0) %" } ?? "")
    }

    /// Usable battery size: the user's setting, else what the car reports (or works out from energy left and %),
    /// else a default for the car type (plug-in hybrids ~11.5 kWh, electric E-5008 73 kWh).
    static func usableKwh(_ st: VehicleStatus) -> Double {
        if let own = settings?.value.batteryKwh, own > 0 { return own }
        if let cap = st.capacityKwh, cap > 1 { return cap }
        if let r = st.residualKwh, let pct = st.batteryPct, pct >= 10 {
            let worked = r / (pct / 100.0)
            if worked >= 5.0 && worked <= 150.0 { return worked }
        }
        return st.energyType == "Hybrid" ? 11.5 : 73.0
    }

    private static func energyIn(_ st: VehicleStatus) -> Double? {
        if let r = st.residualKwh { return r }
        return st.batteryPct.map { $0 / 100.0 * usableKwh(st) }
    }

    /** The last car reports, one line each, for the log (to see how the battery level moved). */
    static func history() -> [String] {
        (prefs?.string(k("hist")) ?? "").components(separatedBy: "\n").filter { !$0.allSatisfy({ $0.isWhitespace }) }
    }

    /** The text after the second space: a report line without its date and time. */
    private static func afterTwoSpaces(_ s: String) -> String {
        var rest = Substring(s)
        for _ in 0..<2 {
            guard let i = rest.firstIndex(of: " ") else { return String(rest) }
            rest = rest[rest.index(after: i)...]
        }
        return String(rest)
    }

    private static func remember(_ p: KeyValueStore, _ st: VehicleStatus, carLevel: Double? = nil) {
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = timeZone
        let c = cal.dateComponents([.day, .month, .hour, .minute], from: Date(timeIntervalSince1970: Double(st.updatedAtMillis ?? clock()) / 1000))
        let t = String(format: "%02d.%02d %02d:%02d", c.day ?? 0, c.month ?? 0, c.hour ?? 0, c.minute ?? 0)
        func text<T>(_ v: T?) -> String { v.map { "\($0)" } ?? "null" }
        let car = (carLevel.map { JSONValue.javaInt($0) }).flatMap { c in c != st.batteryPct.map({ JSONValue.javaInt($0) }) ? " (car says \(c))" : nil } ?? ""
        let line = "\(t) level=\(text(st.batteryPct.map { JSONValue.javaInt($0) }))\(car) residual=\(text(st.residualKwh.map { Fmt.fixed($0, 1) })) " +
            "status=\(text(st.chargingStatus)) type=\(text(st.chargeType)) plugged=\(st.plugged) preheat=\(st.preconditioningOn)"
        let old = history()
        if let first = old.first, afterTwoSpaces(first) == afterTwoSpaces(line) { return }
        p.set(k("hist"), ([line] + old).prefix(30).joined(separator: "\n"))
    }

    /// The scheduled start, when LionFlow knows it is turned on. The car reports its start time also when the
    /// timer is turned off (in the car or in MyPeugeot), and the API has no on/off for it. So it is on when LionFlow
    /// turned it on, or when the car started charging at that time; off when LionFlow turned it off, or when the car
    /// started charging at another time. A car that is plugged in and not charging may as well be waiting for a
    /// charger that waits for power, so that alone says nothing.
    static func scheduledStart(_ st: VehicleStatus) -> (hour: Int, minute: Int)? {
        guard let h = st.nextDelayedHour else { return nil }
        let m = st.nextDelayedMinute ?? 0
        lock.lock(); defer { lock.unlock() }
        guard let p = prefs else { return nil }
        learnStartMode(p, st, h, m)
        return p.string(k("startMode")) == "delayed" ? (h, m) : nil
    }

    /// Learns from when charging starts: between the last report without charging and this one.
    private static func learnStartMode(_ p: KeyValueStore, _ st: VehicleStatus, _ h: Int, _ m: Int) {
        guard let at = st.updatedAtMillis else { return }
        let last = Int64(p.string(k("modeSeenAt")) ?? "") ?? 0
        if at <= last { return }
        let wasCharging = (p.string(k("modeSeenCharging")) ?? "true") == "true"
        p.set(k("modeSeenAt"), String(at))
        p.set(k("modeSeenCharging"), st.isCharging ? "true" : "false")
        // A start or stop LionFlow sent since the last report explains the change itself: what was sent stands
        // (else turning the timer off and charging past its time, unseen until the next read, turned it back on).
        let sentSince = (Int64(p.string(k("startModeAt")) ?? "") ?? 0) >= last
        // Fast (DC) charging doesn't wait for the timer, so it says nothing about it.
        if st.isCharging && !wasCharging && !sentSince && st.chargingMode != "Quick" && at - last < 36 * 3_600_000 {
            let start = nextAt(last, h, m)
            p.set(k("startMode"), start <= at + 5 * 60_000 ? "delayed" : "immediate")
        }
    }

    /// The first time it is h:m on the phone's clock after `from`.
    private static func nextAt(_ from: Int64, _ h: Int, _ m: Int) -> Int64 {
        let cal = Calendar.current
        let d = Date(timeIntervalSince1970: Double(from) / 1000)
        var c = cal.dateComponents([.year, .month, .day], from: d)
        c.hour = h; c.minute = m; c.second = 0
        var t = cal.date(from: c) ?? d
        if t <= d { t = cal.date(byAdding: .day, value: 1, to: t) ?? t.addingTimeInterval(86_400) }
        return Int64((t.timeIntervalSince1970 * 1000).rounded())
    }

    static func rememberStartMode(immediate: Bool) {
        lock.lock(); defer { lock.unlock() }
        prefs?.set(k("startMode"), immediate ? "immediate" : "delayed")
        prefs?.set(k("startModeAt"), String(Int64(Date().timeIntervalSince1970 * 1000)))
    }

    /// "Always charge right away": whether to start charging now. The car can turn its own scheduled start back on
    /// (set in the car or in the brand's app), so a plugged-in car may wait for it. Once each time the car is plugged
    /// in (two tries, five minutes apart), never after LionFlow itself stopped charging while it was plugged in, and
    /// not when it is full, at the charge limit or pre-heating. `rightAwayTried` is called when a try is sent.
    /// The same as in the Android app (model/ChargePower.kt).
    static func rightAwayDue(_ st: VehicleStatus, limitPct: Int?, now: Int64 = Int64(Date().timeIntervalSince1970 * 1000)) -> Bool {
        lock.lock(); defer { lock.unlock() }
        guard let p = prefs else { return false }
        if !st.plugged { p.set(k("nowSession"), ""); return false }
        let parts = (p.string(k("nowSession")) ?? "").split(separator: ",").map(String.init)
        var since = parts.count > 0 ? Int64(parts[0]) : nil
        if since == nil { since = now; p.set(k("nowSession"), "\(now),0,0") }
        let tries = parts.count > 1 ? Int(parts[1]) ?? 0 : 0
        let last = parts.count > 2 ? Int64(parts[2]) ?? 0 : 0
        let bat = st.batteryPct ?? 100
        let waiting = !st.isCharging && !st.preconditioningOn && st.chargingStatus != "Finished" && bat < 99 &&
            (limitPct == nil || bat < Double(limitPct! - 1))
        let stoppedByLionFlow = p.string(k("startMode")) == "delayed" && (Int64(p.string(k("startModeAt")) ?? "") ?? 0) >= since! - 60_000
        let fresh = now - (st.updatedAtMillis ?? 0) < 30 * 60_000
        return waiting && fresh && tries < 2 && now - last >= 5 * 60_000 && !stoppedByLionFlow
    }

    static func rightAwayTried(now: Int64 = Int64(Date().timeIntervalSince1970 * 1000)) {
        lock.lock(); defer { lock.unlock() }
        guard let p = prefs else { return }
        let parts = (p.string(k("nowSession")) ?? "").split(separator: ",").map(String.init)
        let since = parts.count > 0 ? Int64(parts[0]) ?? now : now
        let tries = parts.count > 1 ? Int(parts[1]) ?? 0 : 0
        p.set(k("nowSession"), "\(since),\(tries + 1),\(now)")
    }

    private static func doubles(_ text: String?) -> [Double] {
        (text ?? "").components(separatedBy: ",").compactMap { JSONValue.javaParseDouble($0) }
    }

    /// Some cars without a sunroof report one that is open ("RoofWindow": Open) all the time. A car that has one
    /// reports it closed now and then, so the sunroof only counts once this car has been seen reporting it closed.
    private static func fixRoof(_ st: VehicleStatus) -> VehicleStatus {
        guard let p = prefs else { return st }
        let roof = (st.raw.optJSONObject("doorsState")?.optJSONArray("opening")?.objects() ?? [])
            .filter { $0.optString("identifier").lowercased() == "roofwindow" }
        if roof.contains(where: { $0.optString("state") == "Closed" }) && p.string(k("roofSeen")) != "1" { p.set(k("roofSeen"), "1") }
        if p.string(k("roofSeen")) == "1" { return st }
        var out = st
        out.openDoors = st.openDoors.filter { $0.lowercased() != "roofwindow" }
        return out
    }

    /// Some cars (early e-208 and Corsa-e) report a battery size and energy left far below the real ones. When the
    /// user has entered the battery size and the car reports clearly less, the user's size wins and the energy left
    /// is worked out from the battery %, so charging power, charged kWh and battery health are not scaled down.
    /// What the car's own trip energy is multiplied by: the battery size set in Settings over the size the car reports,
    /// when the car reports clearly less (the same rule as for the status), else 1.
    static func tripEnergyScale(_ st: VehicleStatus?) -> Double {
        guard let own = settings?.value.batteryKwh, own > 0, let st = st, st.energyType != "Fuel",
              let cap = VehicleStatus.reportedCapacityKwh(st.raw), cap < own * 0.85 else { return 1.0 }
        return own / cap
    }

    private static func fixCapacity(_ st: VehicleStatus) -> VehicleStatus {
        guard let own = settings?.value.batteryKwh, own > 0, let cap = st.capacityKwh,
              st.energyType != "Fuel", cap < own * 0.85 else { return st }
        var out = st
        out.capacityKwh = own
        out.residualKwh = st.batteryPct.map { $0 / 100.0 * own }
        return out
    }

    /// Call on every fresh car report. Fixes a missing/0 range and remembers charging samples.
    /// Returns the status to use.
    static func record(_ raw: VehicleStatus) -> VehicleStatus {
        lock.lock()
        defer { lock.unlock() }
        let st = applyPendingPrograms(fixRange(fixRoof(fixCapacity(raw))))
        ChargeLog.observe(st)
        CarTrips.observe(st)
        guard let p = prefs else { return st }
        remember(p, st, carLevel: raw.batteryPct)
        if !st.isCharging {
            p.set(k("s"), nil)
            return st
        }
        guard let t = st.energyAtMillis ?? st.updatedAtMillis, let e = energyIn(st) else { return st }
        let arr = load()
        if let newest = arr.last, newest.0 == t { return st }
        let keep = (arr + [(t, e)]).filter { t - $0.0 <= 45 * 60_000 }.suffix(12)
        let a = JSONArray()
        for s in keep { a.put(JSONArray().put(s.0).put(s.1)) }
        p.set(k("s"), a.toString())
        return st
    }

    // MARK: Pre-heating schedules just sent

    private static func key(_ p: Program) -> String {
        [p.days.sorted().joined(separator: ","), String(p.hour), String(p.minute), String(p.enabled)].joined(separator: "|")
    }

    /** Remember schedules sent to the car; the carmaker's status can show the old ones for a while. */
    static func setPendingPrograms(_ list: [Program]) {
        let programs = JSONArray()
        for p in list {
            programs.put(JSONObject().put("slot", p.slot).put("days", JSONArray(p.days)).put("hour", p.hour).put("minute", p.minute).put("on", p.enabled))
        }
        settings?.pendingPrograms = JSONObject().put("time", clock()).put("programs", programs).toString()
    }

    static func pendingPrograms() -> [Program]? {
        let raw = settings?.pendingPrograms ?? ""
        if raw.allSatisfy({ $0.isWhitespace }) { return nil }
        guard let j = try? JSONObject(raw), j.has("time"), let a = j.optJSONArray("programs") else { return nil }
        if clock() - j.optLong("time") > 2 * 3_600_000 {
            settings?.pendingPrograms = ""
            return nil
        }
        var out: [Program] = []
        for i in 0..<a.length() {
            guard let o = a.optJSONObject(i), let d = o.optJSONArray("days"), o.has("slot"), o.has("hour"), o.has("minute"), o.has("on") else { return nil }
            out.append(Program(slot: o.optInt("slot"), days: d.strings(), hour: o.optInt("hour"), minute: o.optInt("minute"), enabled: o.optBoolean("on")))
        }
        return out
    }

    /** Until the car's status shows the new schedules, use the ones we sent (so they don't vanish or get overwritten). */
    private static func applyPendingPrograms(_ st: VehicleStatus) -> VehicleStatus {
        guard let pend = pendingPrograms() else { return st }
        let car = Set(st.programs.map { key($0) })
        let want = Set(pend.map { key($0) })
        if car == want {
            settings?.pendingPrograms = ""
            return st
        }
        // The car's list is still the old one for a while. If it changes to something that is neither the old nor the new list,
        // someone else (another phone, the carmaker's app) edited the schedules: show the car's list instead of ours.
        guard let raw = try? JSONObject(settings?.pendingPrograms ?? "") else { return st }
        let carKey = car.sorted().joined(separator: ";")
        let base = raw.optString("base", "")
        if base.isEmpty {
            raw.put("base", carKey)
            settings?.pendingPrograms = raw.toString()
        } else if base != carKey {
            settings?.pendingPrograms = ""
            return st
        }
        var out = st
        out.programs = pend
        return out
    }

    /// The carmaker's API sometimes reports 0 km range (often when plugged in or asleep) even with a full battery.
    /// Then we use km-per-% learned from the last real reading, or a plain estimate (usable kWh at ~19 kWh/100 km).
    private static func fixRange(_ st: VehicleStatus) -> VehicleStatus {
        if st.energyType == "Fuel" { return st }
        guard let pct = st.batteryPct else { return st }
        if let range = st.rangeKm, range > 0 {
            if pct >= 5 {
                let perPct = range / pct
                if perPct >= 1.0 && perPct <= 10.0 { prefs?.set(k("kmPerPct"), "\(Float(perPct))") }
            }
            return st
        }
        if pct < 1 { return st }
        var perPct = usableKwh(st) / 19.0 * 100.0 / 100.0
        if let text = prefs?.string(k("kmPerPct")), let learned = Float(text), learned > 0 { perPct = Double(learned) }
        var out = st
        out.rangeKm = Double((pct * perPct).roundToLong)
        out.rangeEstimated = true
        return out
    }

    private static func load() -> [(Int64, Double)] {
        guard let a = try? JSONArray(prefs?.string(k("s")) ?? "[]") else { return [] }
        var out: [(Int64, Double)] = []
        for i in 0..<a.length() {
            guard let x = a.optJSONArray(i), x.length() >= 2 else { return [] }
            out.append((x.optLong(0), x.optDouble(1)))
        }
        return out
    }

    static func reading(_ st: VehicleStatus?) -> Reading? {
        guard let st = st, st.isCharging else { return nil }
        let max = st.chargingMode == "Quick" ? 250.0 : 23.0
        let samples = load()
        if let newest = samples.last {
            let base = samples.last { s in
                let gap = newest.0 - s.0
                return gap >= 4 * 60_000 && gap <= 40 * 60_000
            }
            if let base = base {
                let kw = (newest.1 - base.1) / (Double(newest.0 - base.0) / 3_600_000.0)
                if kw >= 0.5 && kw <= max { return Reading(kw: kw, measured: true) }
            }
        }
        guard let rem = st.remainingMinutes, rem > 0 else { return nil }
        let need: Double
        if let res = st.residualKwh, let cap = st.capacityKwh { need = cap - res }
        else if let pct = st.batteryPct { need = usableKwh(st) * (100 - pct) / 100.0 }
        else { return nil }
        let kw = need / (Double(rem) / 60.0)
        return kw >= 0.5 && kw <= max ? Reading(kw: kw, measured: false) : nil
    }

    static func format(_ r: Reading) -> String {
        Fmt.fixed(r.kw, r.kw < 10 ? 1 : 0) + " kW" + (r.measured ? "" : " (est.)")
    }

    /// How fast the car charges, in the unit chosen in Settings: `unit` "kw" (kW), "range" (km/h, or mph with
    /// `miles`) or "pct" (% per hour). Falls back to what is known. Nil when neither is known.
    /// The charging power worked out from the range the car says it adds per hour and what a km costs in battery
    /// (usable kWh × level ÷ range). The car reports that range from the start, before LionFlow has measured the power.
    static func fromRange(_ st: VehicleStatus) -> Reading? {
        guard let rate = st.chargingRateKmh, rate > 0, let pct = st.batteryPct, pct > 0, let km = st.rangeKm, km > 0 else { return nil }
        let kw = rate * usableKwh(st) * pct / 100.0 / km
        let max = st.chargingMode == "Quick" ? 250.0 : 23.0
        return kw >= 0.5 && kw <= max ? Reading(kw: kw, measured: false) : nil
    }

    /// The power: measured, else worked out from the range per hour.
    static func powerLabel(_ st: VehicleStatus?) -> String? {
        guard let st = st, st.isCharging else { return nil }
        return (reading(st) ?? fromRange(st)).map { format($0) }
    }

    static func speed(_ st: VehicleStatus?, _ unit: String, _ miles: Bool) -> String? {
        guard let st = st, st.isCharging else { return nil }
        let r = reading(st) ?? fromRange(st)
        let rate = st.chargingRateKmh.flatMap { $0 > 0 ? $0 : nil }
        let range = rate.map { miles ? "\(($0 * 0.621371).roundToInt) mph" : "\($0.roundToInt) km/h" }
        var perHour: Double? = r.map { $0.kw / usableKwh(st) * 100 }
        if perHour == nil, let k = rate, let pct = st.batteryPct, let km = st.rangeKm, km > 0, pct > 0 { perHour = k * pct / km }
        let pct = perHour.flatMap { $0 > 0 ? Fmt.fixed($0, $0 < 10 ? 1 : 0) + " %/h" : nil }
        switch unit {
        case "range": return range ?? r.map { format($0) }
        case "pct": return pct ?? r.map { format($0) } ?? range
        default: return r.map { format($0) } ?? range
        }
    }

    static func label(_ st: VehicleStatus?) -> String? { reading(st).map { format($0) } }
}

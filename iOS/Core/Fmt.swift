import Foundation

// Numbers and times written the way the Android app writes them, so a value reads the same on both.

/** Milliseconds since 1970, as `System.currentTimeMillis()`. */
func nowMillis() -> Int64 { Int64((Date().timeIntervalSince1970 * 1000).rounded(.down)) }

extension Double {
    /** Kotlin's `roundToInt()` / Java's `Math.round`: a half rounds up (2.5 is 3, -2.5 is -2). */
    var roundToInt: Int { Int(Int32(truncatingIfNeeded: max(Int64(Int32.min), min(Int64(Int32.max), roundToLong)))) }
    var roundToLong: Int64 {
        if isNaN { return 0 }
        let floor = rounded(.down)
        return JSONValue.javaLong(self - floor >= 0.5 ? floor + 1 : floor)
    }
}

enum Fmt {
    /// Java's `String.format(Locale.US, "%.<decimals>f", v)`: the number as it is normally written (its shortest
    /// text), rounded half up at the last place. C's printf rounds the exact binary value instead, so 0.25 with one
    /// decimal is "0.3" here and on Android, where printf would say "0.2".
    static func fixed(_ v: Double, _ decimals: Int, grouping: Bool = false) -> String {
        if v.isNaN { return "NaN" }
        if v.isInfinite { return v < 0 ? "-Infinity" : "Infinity" }
        guard var dec = Decimal(string: "\(abs(v))", locale: Locale(identifier: "en_US_POSIX")) else { return String(format: "%.\(decimals)f", v) }
        var rounded = Decimal()
        NSDecimalRound(&rounded, &dec, decimals, .plain)
        var text = NSDecimalString(&rounded, Locale(identifier: "en_US_POSIX"))
        if text.contains("e") || text.contains("E") { return String(format: "%.\(decimals)f", v) }
        var whole = text
        var frac = ""
        if let dot = text.firstIndex(of: ".") {
            whole = String(text[text.startIndex..<dot])
            frac = String(text[text.index(after: dot)...])
        }
        while frac.count < decimals { frac += "0" }
        if grouping { whole = group(whole) }
        text = decimals > 0 ? whole + "." + frac : whole
        let negative = v < 0 || (v == 0 && v.sign == .minus)
        return negative ? "-" + text : text
    }

    /** Java's "%,d": 13412 as "13,412". */
    static func grouped(_ n: Int64) -> String { (n < 0 ? "-" : "") + group(String(n.magnitude)) }

    private static func group(_ digits: String) -> String {
        var out = ""
        for (i, ch) in digits.enumerated() {
            if i > 0 && (digits.count - i) % 3 == 0 { out.append(",") }
            out.append(ch)
        }
        return out
    }

    /** Hour and minute as "07:05" (Java's "%02d:%02d"). */
    static func hhmm(_ hour: Int, _ minute: Int) -> String { String(format: "%02d:%02d", hour, minute) }
}

/** `decimals` = 1 for trip distances ("14.5 km"); whole kilometres otherwise. */
func fmtDistance(_ km: Double?, _ s: AppSettings, decimals: Int = 0) -> String {
    guard let km = km else { return "—" }
    let v = s.distanceUnit == "mi" ? km * 0.621371 : km
    let unit = s.distanceUnit == "mi" ? " mi" : " km"
    return (decimals > 0 ? Fmt.fixed(v, decimals, grouping: true) : Fmt.grouped(v.roundToLong)) + unit
}

/** A speed in the unit chosen for distances: "80 km/h" or "50 mph". */
func fmtSpeed(_ kmh: Double, _ s: AppSettings) -> String {
    s.distanceUnit == "mi" ? "\((kmh * 0.621371).roundToLong) mph" : "\(kmh.roundToLong) km/h"
}

func fmtTemp(_ c: Double?, _ s: AppSettings, unit: Bool = true) -> String {
    guard let c = c, !c.isNaN else { return "—" }
    return s.tempUnit == "f" ? "\((c * 9 / 5 + 32).roundToLong)°\(unit ? "F" : "")" : "\(c.roundToLong)°\(unit ? "C" : "")"
}

func minutesAgo(_ then: Int64, _ now: Int64) -> String {
    if then <= 0 { return "not updated yet" }
    let m = (now - then) / 60_000
    if m < 1 { return "just now" }
    if m < 60 { return "\(m) min ago" }
    if m < 60 * 24 { return "\(m / 60) h ago" }
    return "\(m / 1440) d ago"
}

/// Presentation only: calculations and stored fuel volumes stay in litres and kilometres.
enum FuelEconomy {
    static func unit(_ preference: String) -> String { preference == "mpg" ? "MPG" : "l/100 km" }
    static func value(_ litersPer100: Double, _ preference: String) -> Double? {
        guard litersPer100.isFinite, litersPer100 >= 0 else { return nil }
        if preference != "mpg" { return litersPer100 }
        guard litersPer100 > 0 else { return nil }
        let mpg = 282.4809363 / litersPer100
        return mpg.isFinite ? mpg : nil
    }
    static func number(_ litersPer100: Double, _ preference: String) -> String {
        value(litersPer100, preference).map { Fmt.fixed($0, 1) } ?? "—"
    }
    static func format(_ litersPer100: Double, _ preference: String) -> String {
        number(litersPer100, preference) + " " + unit(preference)
    }
}

/// Presentation only: electric consumption stays in kWh/100 km. The display unit is "km" (kWh/100 km), "kmkwh" (km/kWh)
/// or "mi" (mi/kWh, always with miles as the distance unit). `mode` picks it from the settings.
enum EnergyEconomy {
    /// The display unit: miles always show mi/kWh; with km, "perkwh" shows km/kWh and anything else kWh/100 km.
    static func mode(_ distanceUnit: String, _ energyEconomyUnit: String) -> String {
        distanceUnit == "mi" ? "mi" : (energyEconomyUnit == "perkwh" ? "kmkwh" : "km")
    }
    static func unit(_ unit: String) -> String {
        switch unit { case "mi": return "mi/kWh"; case "kmkwh": return "km/kWh"; default: return "kWh/100 km" }
    }
    static func value(_ kwhPer100: Double, _ unit: String) -> Double? {
        guard kwhPer100.isFinite, kwhPer100 >= 0 else { return nil }
        if unit != "mi" && unit != "kmkwh" { return kwhPer100 }
        guard kwhPer100 > 0 else { return nil }
        let v = unit == "mi" ? 100 / kwhPer100 / 1.609344 : 100 / kwhPer100
        return v.isFinite ? v : nil
    }
    static func number(_ kwhPer100: Double, _ unit: String) -> String {
        value(kwhPer100, unit).map { Fmt.fixed($0, 1) } ?? "—"
    }
    /// "17.2 kWh/100 km", "5.8 km/kWh" or "3.6 mi/kWh".
    static func format(_ kwhPer100: Double, _ unit: String) -> String {
        number(kwhPer100, unit) + " " + self.unit(unit)
    }
    /// "17.2 kWh/100" (short, as in the trip list), "5.8 km/kWh" or "3.6 mi/kWh".
    static func short(_ kwhPer100: Double, _ unit: String) -> String {
        number(kwhPer100, unit) + (unit == "km" ? " kWh/100" : " " + self.unit(unit))
    }
}

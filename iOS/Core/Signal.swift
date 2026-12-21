import Foundation

/// The car's mobile signal, as it sends it with its position (lastPosition › properties › signalQuality).
///
/// Stellantis doesn't document the scale. The values seen (7 on a car another app calls "bad", 9 on a car parked
/// indoors) fit the usual modem scale (CSQ): 0 to 31, where 99 means unknown. It is read the way phones do it,
/// as 0 to 5 bars: below 10 is weak, 10–14 moderate, 15–19 good, 20–24 very good, 25 and up excellent.
/// The same as Signal.kt in the Android app.
enum Signal {
    /// 0 to 5 bars, or nil when the car gave no value (or 99, unknown).
    static func bars(_ quality: Int?) -> Int? {
        guard let q = quality else { return nil }
        switch q {
        case 0: return 0
        case 1...9: return 1
        case 10...14: return 2
        case 15...19: return 3
        case 20...24: return 4
        case 25...31: return 5
        default: return nil
        }
    }

    /// The bars in a word (English; the screens translate it).
    static func word(_ bars: Int) -> String {
        switch bars {
        case 0: return "No signal"
        case 1: return "Weak"
        case 2: return "Moderate"
        case 3: return "Good"
        case 4: return "Very good"
        default: return "Excellent"
        }
    }

    /// The value from lastPosition › properties: 0 to 31, or nil (99 means unknown).
    static func quality(_ props: JSONObject?) -> Int? {
        guard let v = props?.num("signalQuality"), v >= 0, v <= 31 else { return nil }
        return Int(v)
    }
}

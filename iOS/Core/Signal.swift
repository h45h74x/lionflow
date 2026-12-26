import Foundation

/// How good the car's GPS signal was at its last position (lastPosition › properties › signalQuality).
///
/// It says nothing about the mobile network. Stellantis gives no scale, and nearly every car sends 9 all the time,
/// so the app shows the plain number in Car data and doesn't judge it.
enum Signal {
    /// The value from lastPosition › properties: 0 to 31, or nil (99 means unknown).
    static func quality(_ props: JSONObject?) -> Int? {
        guard let v = props?.num("signalQuality"), v >= 0, v <= 31 else { return nil }
        return Int(v)
    }
}

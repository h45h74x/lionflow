import Foundation

/// Camp mode's rules, the same as the Android app's (CampMode.kt): what to do after a fresh read of the car. The car
/// stops remote pre-heating by itself after 10–45 minutes, so camp mode starts it again, and ends by itself when the
/// battery reaches the user's limit or the car is driven.
enum CampPlan {
    enum Step: Equatable {
        /** Camp mode is over; the text says why (it has a translation). */
        case end(String)
        /** Send "start pre-heating" again. */
        case start
        /** Pre-heating is still on, or was asked for only a moment ago. */
        case wait
    }

    /** No new start within 6 minutes of the last one: the carmaker's status is often a few minutes late. */
    static let resendMs: Int64 = 6 * 60_000
    /// After a start the car didn't take, the next try comes this soon: the try has usually woken the car (the first
    /// start often goes out while the car is still waking up after LionFlow was opened).
    static let retryMs: Int64 = 90_000
    /** How often LionFlow reads the car while it is open. */
    static let checkMs: Int64 = 5 * 60_000
    /** Camp mode ends after this many starts in a row that the car didn't take. */
    static let maxFails = 3
    /** Said when the car is driven: then pre-heating is left as it is. */
    static let driven = "Camp mode ended: the car is being driven."
    static let minChoices = [15, 20, 30, 40, 50, 60, 70, 80]
    static let roundChoices = [10, 15, 20, 30]

    static func next(moving: Bool, ignition: String?, batteryPct: Double?, preheating: Bool,
                     minPct: Int, lastSend: Int64, now: Int64) -> Step {
        if moving || ignition == "Drive" || ignition == "StartUp" { return .end(driven) }
        if let pct = batteryPct, pct <= Double(minPct) {
            return .end("Camp mode ended: the battery is at \(Int(pct)) % (your limit is \(minPct) %).")
        }
        if !preheating && now - lastSend > resendMs { return .start }
        return .wait
    }

    static func next(_ st: VehicleStatus, minPct: Int, lastSend: Int64, now: Int64) -> Step {
        next(moving: st.moving, ignition: st.ignition, batteryPct: st.batteryPct, preheating: st.preconditioningOn,
             minPct: minPct, lastSend: lastSend, now: now)
    }

    /** The time of the last start to keep after a start the car didn't take, so the next one comes after [retryMs]. */
    static func lastSendAfterFail(now: Int64) -> Int64 { now - resendMs + retryMs }

    /// When the reminder notification should come: one round after the last start, but never in the past (then in a
    /// minute). Times in milliseconds.
    static func reminderAt(lastSend: Int64, roundMin: Int, now: Int64) -> Int64 {
        max(lastSend + Int64(roundMin) * 60_000, now + 60_000)
    }
}

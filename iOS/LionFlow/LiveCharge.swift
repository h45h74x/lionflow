import Foundation
import ActivityKit

/// Starts, updates and ends the Live Activity of a charging or pre-heating session (app only; the widget draws it).
/// It is refreshed whenever the app reads the car (open, or a background read), so it is not a second-by-second view.
@available(iOS 16.1, *)
enum LiveCharge {
    private static func content(_ snap: WidgetSnapshot) -> LiveChargeAttributes.ContentState {
        LiveChargeAttributes.ContentState(line: snap.charging ? snap.chargeLine : snap.cabinText,
                                          battery: snap.batteryText == "—" ? "—" : snap.batteryText + " %",
                                          range: snap.rangeText + snap.rangeUnit,
                                          charging: snap.charging)
    }

    /// Apple only lets the app start a Live Activity while it is in the foreground; in the background an existing
    /// one may only be updated or ended. So `foreground` is false for background reads.
    static func sync(_ snap: WidgetSnapshot, foreground: Bool) {
        let active = snap.hasData && (snap.charging || snap.precond)
        let state = content(snap)
        let running = Activity<LiveChargeAttributes>.activities
        if running.isEmpty {
            guard active, foreground, ActivityAuthorizationInfo().areActivitiesEnabled else { return }
            _ = try? Activity.request(attributes: LiveChargeAttributes(carName: snap.name), contentState: state, pushType: nil)
            return
        }
        for activity in running {
            Task {
                if active { await activity.update(using: state) }
                else { await activity.end(using: state, dismissalPolicy: .immediate) }
            }
        }
    }
}

import Foundation
import UserNotifications

/// Local alerts from car-status changes, with the same rules and words as the Android app (StatusWorker.kt).
/// Called by `WidgetBridge.update()`, which runs both when the app is open and after a background read. iOS decides
/// when a background read runs, so an alert can come late. The last state is kept in `notifySnapshot`, like Android.
@MainActor
final class CarNotifier {
    static let shared = CarNotifier()

    private struct State: Codable, Equatable {
        var charging = ""
        var precond = false
        var unlockedSince: Int64 = 0
        var unlockedReport: Int64 = 0
        var unlockedNotified = false
        var odo: Double = -1
        var low = false
        var service = false
    }

    /// Asked only when the user touches an alert setting, never at launch.
    /// `then`: told on the main thread once the user has answered.
    static func ask(then: (() -> Void)? = nil) {
        UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound]) { _, _ in
            if let then = then { DispatchQueue.main.async { then() } }
        }
    }

    func check(_ model: AppModel) {
        let s = model.prefs
        guard model.ui.phase == .ready, !model.isDemo, let st = model.ui.status else { return }
        let anyOn = s.notifyChargeDone || s.notifyChargeStopped || s.notifyPreheat || s.notifyUnlocked || s.notifyLowBattery || s.notifyService
        let saved = model.settings.notifySnapshot
        let prev = saved.data(using: .utf8).flatMap { try? JSONDecoder().decode(State.self, from: $0) }
        let now = Int64(Date().timeIntervalSince1970 * 1000)

        // Only count as parked if the car isn't moving and hasn't driven since the last check.
        let odo = st.odometerKm ?? -1
        let drove = odo >= 0 && (prev?.odo ?? -1) >= 0 && abs(odo - (prev?.odo ?? -1)) > 0.05
        let parkedUnlocked = st.locked == false && st.ignition == "Stop" && !st.moving
        let keep = !drove && (prev?.unlockedSince ?? 0) > 0
        let unlockedSince: Int64 = parkedUnlocked ? (keep ? prev!.unlockedSince : now) : 0
        var unlockedReport: Int64 = 0
        if unlockedSince > 0 {
            let kept = keep ? (prev?.unlockedReport ?? 0) : 0
            unlockedReport = kept > 0 ? kept : (LockHold.reportedAt(st) ?? now)
        }
        var warned = unlockedSince > 0 && keep && (prev?.unlockedNotified ?? false)
        let lowNow = st.energyType != "Fuel" && (st.batteryPct ?? 100) < 20
        let serviceSoon = (st.kmToService ?? .greatestFiniteMagnitude) < 1000 || (st.daysToService ?? .greatestFiniteMagnitude) < 30
        let pct = st.batteryPct.map { String(Int($0)) } ?? "?"

        // The first time there is nothing to compare with: only remember the state.
        if let prev = prev, anyOn {
            if s.notifyChargeDone && prev.charging == "InProgress" && st.chargingStatus == "Finished" {
                post("lf.chargeDone", "Charging complete", tr("Battery at {0} %.").replacingOccurrences(of: "{0}", with: pct))
            }
            if s.notifyChargeStopped && prev.charging == "InProgress" && (st.chargingStatus == "Stopped" || st.chargingStatus == "Failure") {
                post("lf.chargeStopped", "Charging stopped", tr("Charging was interrupted at {0} %.").replacingOccurrences(of: "{0}", with: pct))
            }
            if s.notifyPreheat && prev.precond && !st.preconditioningOn {
                post("lf.preheat", "Pre-heating finished", tr("Your car should be warm and ready."))
            }
            // The cloud keeps the car's last report, so an "unlocked" from before you locked can linger: only warn
            // when the car reported its locks again 10+ minutes after the first time and still says unlocked. The time
            // of the whole report doesn't count: it moves on with every new battery level (see Android's UnlockedAlert).
            if s.notifyUnlocked && unlockedSince > 0 && !warned && now - unlockedSince > 10 * 60_000
                && (LockHold.reportedAt(st) ?? 0) - unlockedReport >= 10 * 60_000 {
                warned = true
                post("lf.unlocked", "Car left unlocked", tr("Your car has been parked unlocked for a while."))
            }
            if s.notifyLowBattery && lowNow && !prev.low {
                post("lf.low", "Low battery", tr("Battery is at {0} %.").replacingOccurrences(of: "{0}", with: pct))
            }
            if s.notifyService && serviceSoon && !prev.service {
                post("lf.service", "Service coming up", tr("Your next service is due soon."))
            }
        }

        // Plug-in reminder: once a day, at the time chosen (or the first read after it), if the car isn't plugged
        // in and the battery is low. Not only after a change, so it also comes on the first read.
        if s.notifyPlugIn,
           let day = PlugInReminder.dueDay(nowMin: ChargeTimes.minutesNow(), today: PlugInReminder.localDay(), at: s.plugInAt,
                                           lastDay: Int64(model.settings.raw("plugInDay"))),
           PlugInReminder.needsPlugging(energyType: st.energyType, plugged: st.plugged, batteryPct: st.batteryPct, belowPct: s.plugInBelowPct) {
            model.settings.setRaw("plugInDay", String(day))
            post("lf.plugIn", "Plug in the car", tr("The battery is at {0} % and the car isn't plugged in.").replacingOccurrences(of: "{0}", with: pct))
        }

        let next = State(charging: st.chargingStatus ?? "", precond: st.preconditioningOn, unlockedSince: unlockedSince,
                         unlockedReport: unlockedReport, unlockedNotified: unlockedSince > 0 && warned, odo: odo,
                         low: lowNow, service: serviceSoon)
        if next != prev, let data = try? JSONEncoder().encode(next), let text = String(data: data, encoding: .utf8) {
            model.settings.notifySnapshot = text
        }
    }

    private func post(_ id: String, _ title: String, _ body: String) {
        let content = UNMutableNotificationContent()
        content.title = tr(title)
        content.body = body
        content.sound = .default
        let center = UNUserNotificationCenter.current()
        center.getNotificationSettings { settings in
            guard settings.authorizationStatus == .authorized || settings.authorizationStatus == .provisional else { return }
            center.add(UNNotificationRequest(identifier: id, content: content, trigger: nil))
        }
    }
}

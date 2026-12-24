import Foundation
import UserNotifications

/** The names iOS knows the charge-stop notification and its button by. */
enum ChargeStopIds {
    static let category = "lf.chargeStop"
    static let stop = "lf.chargeStop.stop"
    static let failed = "lf.chargeStop.failed"
    static func request(_ vin: String) -> String { "charge-stop-" + vin }
}

/// "Stop charging at X %" on the iPhone, as far as iOS allows: an app can't check on the car whenever it likes, so
/// each time LionFlow reads the car while it charges (app open, or a background read), it works out when the battery
/// reaches the user's % and sets a notification for then, with a "Stop charging" button. The button reads the car
/// again first and only stops charging when that fresh read says it is still charging.
final class ChargeStop: ObservableObject {
    static let shared = ChargeStop()

    /** When the notification comes, by car (VIN), as set now. */
    @Published private(set) var scheduled: [String: Int64] = [:]
    /** What the user answered to notifications (nil until known). */
    @Published private(set) var permission: UNAuthorizationStatus?
    private var pcts: [String: Int] = [:]

    private init() {}

    /** The button on the notification. Registered at launch, and again when one is set (the words follow the app's language). */
    static func register() {
        let stop = UNNotificationAction(identifier: ChargeStopIds.stop, title: tr("Stop charging"), options: [.authenticationRequired])
        let category = UNNotificationCategory(identifier: ChargeStopIds.category, actions: [stop], intentIdentifiers: [], options: [])
        // iOS keeps only the last list it is given: camp mode's buttons go in the same one.
        UNUserNotificationCenter.current().setNotificationCategories([category, CampMode.category()])
    }

    /// When the battery reaches `target` %: the car's time to 100 % scaled by how much of the climb is left (AC
    /// charging is steady). Nil when the car doesn't say, or the battery is there already.
    static func reachAt(_ st: VehicleStatus, _ target: Int, now: Int64 = nowMillis()) -> Int64? {
        guard st.isCharging, let soc = st.batteryPct, let rem = st.remainingMinutes, soc < Double(target) else { return nil }
        let minutes = Double(rem) * (Double(target) - soc) / max(100 - soc, 1.0)
        let fresh = st.updatedAtMillis.flatMap { now - $0 < 30 * 60_000 ? $0 : nil }
        return max((fresh ?? now) + JSONValue.javaLong(minutes * 60_000), now + 60_000)
    }

    /** Asks iOS what the user allowed, and which notifications are set from before the app was last closed (for the card). */
    func checkPermission() {
        let center = UNUserNotificationCenter.current()
        center.getNotificationSettings { settings in
            let status = settings.authorizationStatus
            DispatchQueue.main.async { self.permission = status }
        }
        center.getPendingNotificationRequests { requests in
            var found: [String: Int64] = [:]
            let prefix = ChargeStopIds.request("")
            for r in requests where r.identifier.hasPrefix(prefix) {
                guard let next = (r.trigger as? UNCalendarNotificationTrigger)?.nextTriggerDate() else { continue }
                found[String(r.identifier.dropFirst(prefix.count))] = Int64(next.timeIntervalSince1970 * 1000)
            }
            DispatchQueue.main.async {
                for (vin, at) in found where self.scheduled[vin] == nil { self.scheduled[vin] = at }
            }
        }
    }

    /// After each read of the car: sets (or moves) the notification while the car charges towards the user's %, and
    /// takes it away when it doesn't. Only for the car in use; never in demo mode.
    @MainActor
    func sync(_ model: AppModel) {
        guard !model.isDemo, model.ui.phase == .ready, let vin = model.ui.vehicle?.vin, let st = model.ui.status else { return }
        let s = model.prefs
        guard s.chargeLimitOn, st.isCharging, let at = Self.reachAt(st, s.chargeLimitPct) else {
            cancel(vin, delivered: !st.isCharging)
            return
        }
        if let was = scheduled[vin], abs(was - at) < 60_000, pcts[vin] == s.chargeLimitPct { return }
        schedule(vin, at, s.chargeLimitPct)
    }

    private func schedule(_ vin: String, _ at: Int64, _ pct: Int) {
        Self.register()
        let content = UNMutableNotificationContent()
        content.title = tr("LionFlow: car at \(pct) %")
        content.body = tr("Press and hold to stop charging.")
        content.sound = .default
        content.categoryIdentifier = ChargeStopIds.category
        content.userInfo = ["vin": vin]
        let when = Calendar.current.dateComponents([.year, .month, .day, .hour, .minute, .second], from: Date(timeIntervalSince1970: Double(at) / 1000))
        let request = UNNotificationRequest(identifier: ChargeStopIds.request(vin), content: content,
                                            trigger: UNCalendarNotificationTrigger(dateMatching: when, repeats: false))
        let center = UNUserNotificationCenter.current()
        scheduled[vin] = at
        pcts[vin] = pct
        center.getNotificationSettings { settings in
            let status = settings.authorizationStatus
            let allowed = status == .authorized || status == .provisional
            if allowed { center.add(request) }
            DispatchQueue.main.async {
                self.permission = status
                if !allowed && self.scheduled[vin] == at {
                    self.scheduled[vin] = nil
                    self.pcts[vin] = nil
                }
            }
        }
    }

    /** Takes the notification away (and, once charging is over, one that already came, so its button isn't used late). */
    func cancel(_ vin: String, delivered: Bool = false) {
        let id = ChargeStopIds.request(vin)
        let center = UNUserNotificationCenter.current()
        center.removePendingNotificationRequests(withIdentifiers: [id])
        if delivered { center.removeDeliveredNotifications(withIdentifiers: [id]) }
        if scheduled[vin] != nil { scheduled[vin] = nil }
        pcts[vin] = nil
    }

    /// The "Stop charging" button. Reads the car first and acts only on that fresh status, never on what was read
    /// before. If the car can't be read, nothing is sent and a notification says so.
    @MainActor
    func stop(_ model: AppModel, vin: String?, atLimit: Bool = false) async {
        let before = model.ui.lastRefresh
        // Started by the tap, the app may already be reading the car: wait for that read instead of skipping it.
        for _ in 0..<40 {
            if !model.ui.refreshing { break }
            try? await Task.sleep(nanoseconds: 500_000_000)
        }
        if model.ui.lastRefresh == before { await model.refreshInBackground() }
        guard model.ui.lastRefresh != before, let st = model.ui.status, vin == nil || model.ui.vehicle?.vin == vin else {
            say(tr("LionFlow couldn't read the car, so charging was not stopped. Open LionFlow to check."))
            return
        }
        if !st.isCharging {
            if let v = vin { cancel(v, delivered: true) }
            return
        }
        if !model.remoteReady {
            say(tr("Set up remote control first (Settings › Security)"))
            return
        }
        // Only the charge limit's notification: the end of a charging time must not hold the next one back.
        if atLimit { model.markStoppedAtLimit(st) }
        model.charging(false)
        // Wait for the car's answer while iOS lets the app run (the app says itself if it didn't go through).
        for _ in 0..<40 {
            if model.ui.commandInProgress == nil { break }
            try? await Task.sleep(nanoseconds: 500_000_000)
        }
    }

    private func say(_ text: String) {
        let content = UNMutableNotificationContent()
        content.title = "LionFlow"
        content.body = text
        content.sound = .default
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: ChargeStopIds.failed, content: content, trigger: nil))
    }
}

/// Notifications while the app is open are shown as banners too, and the charge-stop notification's button is
/// handled here. Set as the notification centre's delegate at launch.
final class NotificationHandler: NSObject, UNUserNotificationCenterDelegate {
    func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification,
                                withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void) {
        completionHandler([.banner, .list, .sound])
    }

    func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse,
                                withCompletionHandler completionHandler: @escaping () -> Void) {
        // Camp mode's buttons (see CampMode).
        if response.actionIdentifier == CampIds.again || response.actionIdentifier == CampIds.end {
            let again = response.actionIdentifier == CampIds.again
            Task { @MainActor in
                let model = AppHolder.shared.model
                if again { await CampMode.shared.again(model) } else { CampMode.shared.end(model, why: nil, stopClimate: true) }
                completionHandler()
            }
            return
        }
        guard response.actionIdentifier == ChargeStopIds.stop else {
            completionHandler()
            return
        }
        let vin = response.notification.request.content.userInfo["vin"] as? String
        let atLimit = response.notification.request.identifier.hasPrefix(ChargeStopIds.request(""))
        Task { @MainActor in
            await ChargeStop.shared.stop(AppHolder.shared.model, vin: vin, atLimit: atLimit)
            completionHandler()
        }
    }
}

/// LionFlow's charging times on the iPhone. The car starts by itself when a charging time opens (its scheduled start
/// is set to it), but an iPhone app can't stop it in the background when the time ends. So while the car is plugged
/// in, a notification is set for the end of the current (or next) charging time, with the same "Stop charging"
/// button as the charge limit: it reads the car first, and stopping sets the car to wait for the next charging time.
final class ChargeWindowAlert {
    static let shared = ChargeWindowAlert()
    private var scheduled: [String: Int64] = [:]
    private init() {}

    private static func request(_ vin: String) -> String { "charge-window-" + vin }

    /** After each read of the car (and when the charging times change). Only for the car in use; never in demo mode. */
    @MainActor
    func sync(_ model: AppModel) {
        guard !model.isDemo, model.ui.phase == .ready, let vin = model.ui.vehicle?.vin, let st = model.ui.status else { return }
        let ws = ChargeTimes.windows(model.prefs)
        let nowMin = ChargeTimes.minutesNow()
        let today = ChargeTimes.dayNow()
        guard model.remoteReady, st.plugged, st.chargingStatus != "Finished", (st.batteryPct ?? 0) < 99,
              let w = ChargeTimes.currentOrNext(nowMin, today, ws), w.from != w.to else {
            cancel(vin)
            return
        }
        // To the minute: the end of that charging time, today or tomorrow.
        let start = Calendar.current.date(bySetting: .second, value: 0, of: Date()) ?? Date()
        let at = Int64(start.timeIntervalSince1970 * 1000) + Int64(ChargeTimes.minutesUntil(nowMin, w.to)) * 60_000
        if scheduled[vin] == at { return }
        let next = ChargeTimes.nextStart(w.to, ChargeTimes.dayNow(Date(timeIntervalSince1970: Double(at) / 1000)), ws)
        let content = UNMutableNotificationContent()
        content.title = tr("LionFlow: your charging time ends")
        content.body = tr("Press and hold to stop charging. The car starts again at {0}.").replacingOccurrences(of: "{0}", with: TimeFmt.hm(next / 60, next % 60))
        content.sound = .default
        content.categoryIdentifier = ChargeStopIds.category
        content.userInfo = ["vin": vin]
        let when = Calendar.current.dateComponents([.year, .month, .day, .hour, .minute, .second], from: Date(timeIntervalSince1970: Double(at) / 1000))
        let request = UNNotificationRequest(identifier: Self.request(vin), content: content,
                                            trigger: UNCalendarNotificationTrigger(dateMatching: when, repeats: false))
        scheduled[vin] = at
        ChargeStop.register()
        let center = UNUserNotificationCenter.current()
        center.getNotificationSettings { settings in
            let allowed = settings.authorizationStatus == .authorized || settings.authorizationStatus == .provisional
            if allowed { center.add(request) }
            else { DispatchQueue.main.async { if self.scheduled[vin] == at { self.scheduled[vin] = nil } } }
        }
    }

    func cancel(_ vin: String) {
        // Also one set before the app was last closed.
        scheduled[vin] = nil
        UNUserNotificationCenter.current().removePendingNotificationRequests(withIdentifiers: [Self.request(vin)])
    }
}

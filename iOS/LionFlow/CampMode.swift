import Foundation
import UIKit
import UserNotifications

/** The names iOS knows camp mode's notification and its buttons by. */
enum CampIds {
    static let category = "lf.camp"
    static let again = "lf.camp.again"
    static let end = "lf.camp.end"
    static let round = "camp-round"
    static let note = "camp-note"
}

/// Camp mode on the iPhone: keeps the cabin warm or cool for hours by starting pre-heating again each time the car
/// stops it (the rules are in CampPlan, the same as the Android app's). An iPhone app can't send commands whenever it
/// likes in the background, so the user picks how it keeps going:
/// - "open": while LionFlow is open on the screen it reads the car every 5 minutes and starts pre-heating again by
///   itself, and the screen doesn't lock. If LionFlow is closed anyway, a notification comes instead.
/// - "notify": the phone can be locked. When a round should be over, a notification comes with a "Start again"
///   button, which reads the car first and then starts pre-heating.
/// While LionFlow is open both work the same way. Like ChargeStop, what touches the app's state runs on the main actor.
final class CampMode: ObservableObject {
    static let shared = CampMode()

    private enum Key {
        static let on = "campOn", min = "campMinPct", how = "campHow", round = "campRoundMin"
        static let last = "campLastSend", fails = "campFails"
    }

    @Published private(set) var on = false
    @Published private(set) var how = "open"
    @Published private(set) var minPct = 70
    @Published private(set) var roundMin = 20
    /** When the next notification comes (milliseconds), while one is set. */
    @Published private(set) var nextReminder: Int64?
    /** What the user answered to notifications (nil until known). */
    @Published private(set) var permission: UNAuthorizationStatus?

    private var loop: Task<Void, Never>?
    private var loaded = false

    private init() {}

    @MainActor
    private var settings: SettingsStore { AppHolder.shared.model.settings }
    @MainActor
    private var lastSend: Int64 {
        get { Int64(settings.raw(Key.last)) ?? 0 }
        set { settings.setRaw(Key.last, String(newValue)) }
    }
    @MainActor
    private var fails: Int {
        get { Int(settings.raw(Key.fails)) ?? 0 }
        set { settings.setRaw(Key.fails, String(newValue)) }
    }

    /** Reads what was saved (once). */
    @MainActor
    func load() {
        if loaded { return }
        loaded = true
        let s = settings
        on = s.raw(Key.on) == "1"
        how = s.raw(Key.how) == "notify" ? "notify" : "open"
        minPct = Int(s.raw(Key.min)).map { min(max($0, 10), 80) } ?? 70
        roundMin = Int(s.raw(Key.round)).map { min(max($0, 5), 60) } ?? 20
    }

    @MainActor
    func setMinPct(_ pct: Int) {
        minPct = min(max(pct, 10), 80)
        settings.setRaw(Key.min, String(minPct))
    }

    @MainActor
    func setHow(_ value: String) {
        how = value == "notify" ? "notify" : "open"
        settings.setRaw(Key.how, how)
        keepScreenOn()
        if on { CarNotifier.ask { Task { @MainActor in self.checkPermission() } } }
    }

    @MainActor
    func setRoundMin(_ minutes: Int) {
        roundMin = min(max(minutes, 5), 60)
        settings.setRaw(Key.round, String(roundMin))
    }

    func checkPermission() {
        UNUserNotificationCenter.current().getNotificationSettings { settings in
            let status = settings.authorizationStatus
            Task { @MainActor in self.permission = status }
        }
    }

    // MARK: On and off

    /** Turns camp mode on and checks the car right away. */
    @MainActor
    func start(_ model: AppModel) {
        load()
        on = true
        settings.setRaw(Key.on, "1")
        lastSend = 0
        fails = 0
        Self.register()
        // Asked only now, when the user turns it on: the notification is the fallback in both ways.
        CarNotifier.ask { Task { @MainActor in self.checkPermission() } }
        keepScreenOn()
        model.services.remote.addLog("camp mode: on (ends at \(minPct) %, \(how))")
        runLoop(model)
    }

    /// Turns camp mode off. With `stopClimate`, pre-heating is stopped too. `why` is said to the user (a banner while
    /// the app is open, a notification when it isn't); nil when the user turned it off.
    @MainActor
    func end(_ model: AppModel, why: String?, stopClimate: Bool) {
        if on { model.services.remote.addLog("camp mode: off (\(why ?? "turned off"))") }
        on = false
        settings.setRaw(Key.on, "0")
        loop?.cancel()
        loop = nil
        cancelReminder()
        keepScreenOn()
        if stopClimate, model.ui.status?.preconditioningOn == true, model.ui.commandInProgress == nil { model.preconditioning(false) }
        guard let why = why else { return }
        if UIApplication.shared.applicationState == .active { model.toastText(why) } else { say(why) }
    }

    // MARK: While the app is open

    /** The app came to the front (or started): camp mode carries on from here. */
    @MainActor
    func foreground(_ model: AppModel) {
        load()
        checkPermission()
        keepScreenOn()
        // Already running (the app only went inactive for a moment, for Face ID say): keep it. Starting it again
        // would cut short a start that is waiting for the car's answer.
        if on && loop == nil {
            model.services.remote.addLog("camp mode: app open, LionFlow starts pre-heating again by itself")
            runLoop(model)
        }
    }

    /** The app went to the background: it can't start pre-heating any more, so the notification takes over. */
    @MainActor
    func background(_ model: AppModel) {
        loop?.cancel()
        loop = nil
        UIApplication.shared.isIdleTimerDisabled = false
        if on && !model.isDemo {
            model.services.remote.addLog("camp mode: app in the background, the notification takes over")
            scheduleReminder()
        }
    }

    /** Keeps the screen from locking while camp mode is on, LionFlow is open and the user picked "open". */
    @MainActor
    private func keepScreenOn() {
        UIApplication.shared.isIdleTimerDisabled = on && how == "open" && UIApplication.shared.applicationState == .active
    }

    @MainActor
    private func runLoop(_ model: AppModel) {
        loop?.cancel()
        // While the app is open, LionFlow itself starts pre-heating again: no notification is needed.
        cancelReminder()
        loop = Task { [weak self] in
            while !Task.isCancelled {
                guard let self = self else { return }
                await self.check(model, wantFresh: nowMillis() - model.ui.lastRefresh >= CampPlan.checkMs)
                try? await Task.sleep(nanoseconds: 60_000_000_000)
            }
        }
    }

    /** Waits (up to 20 s) for a read of the car that is already running. */
    @MainActor
    private func waitForRead(_ model: AppModel) async {
        for _ in 0..<40 {
            if !model.ui.refreshing { return }
            try? await Task.sleep(nanoseconds: 500_000_000)
        }
    }

    /// One check: reads the car when `wantFresh` (or there is no status yet), then ends camp mode, starts pre-heating
    /// again or waits. Returns false when the car couldn't be read.
    @MainActor
    @discardableResult
    private func check(_ model: AppModel, wantFresh: Bool) async -> Bool {
        // Started by a notification's button, the app may still be getting ready.
        for _ in 0..<40 {
            if model.ui.phase != .loading { break }
            try? await Task.sleep(nanoseconds: 500_000_000)
        }
        guard on else { return true }
        guard model.ui.phase == .ready else { return false }
        if !model.remoteReady {
            end(model, why: "Camp mode ended: remote control is not set up.", stopClimate: false)
            return true
        }
        if wantFresh || model.ui.status == nil {
            let before = model.ui.lastRefresh
            await waitForRead(model)
            if model.ui.lastRefresh == before {
                if UIApplication.shared.applicationState == .active {
                    model.refresh()
                    try? await Task.sleep(nanoseconds: 300_000_000)
                    await waitForRead(model)
                } else {
                    // In the background a failed sign-in check never signs out (see AppModel.refreshInBackground).
                    await model.refreshInBackground()
                }
            }
            if model.ui.lastRefresh == before {
                model.services.remote.addLog("camp mode: couldn't read the car")
                return false
            }
        }
        guard on, let st = model.ui.status else { return false }
        switch CampPlan.next(st, minPct: minPct, lastSend: lastSend, now: nowMillis()) {
        case .end(let why):
            end(model, why: why, stopClimate: why != CampPlan.driven)
        case .wait:
            break
        case .start:
            await send(model)
        }
        return true
    }

    /// Starts pre-heating and waits for the car's answer. Three starts in a row that the car didn't take end camp
    /// mode (the app has already said why each one failed).
    @MainActor
    private func send(_ model: AppModel) async {
        for _ in 0..<40 {
            if model.ui.commandInProgress == nil { break }
            try? await Task.sleep(nanoseconds: 500_000_000)
        }
        guard on, model.ui.commandInProgress == nil else {
            if on { model.services.remote.addLog("camp mode: another command is still running, start skipped") }
            return
        }
        let pct = model.ui.status?.batteryPct.map { String(format: "%.0f", $0) } ?? "?"
        lastSend = nowMillis()
        model.preconditioning(true)
        for _ in 0..<120 {
            try? await Task.sleep(nanoseconds: 500_000_000)
            if Task.isCancelled { break }
            if model.ui.commandInProgress == nil { break }
        }
        // Camp mode was stopped or went to the background while waiting: the answer isn't known, so it isn't counted.
        if Task.isCancelled || !on { return }
        // A start the car took shows pre-heating as on straight away (and "already running" counts as taken).
        let took = model.ui.status?.preconditioningOn == true
        fails = took ? 0 : fails + 1
        model.services.remote.addLog("camp mode: pre-heating again at \(pct) % → \(took ? "taken" : "not taken (\(fails) in a row)")")
        if !took && fails >= CampPlan.maxFails {
            end(model, why: "Camp mode ended: the car didn't start pre-heating three times in a row.", stopClimate: false)
        } else if !took {
            // That try has usually woken the car: try again soon instead of after a whole round.
            lastSend = CampPlan.lastSendAfterFail(now: nowMillis())
        }
    }

    // MARK: After a read in the background

    /// After every read of the car (WidgetBridge): in the background camp mode can still end when the car is driven or
    /// the battery reaches the limit. Starting pre-heating is left to the notification: iOS gives a background read
    /// too little time to wait for the car's answer.
    @MainActor
    func afterRead(_ model: AppModel) {
        load()
        guard on, !model.isDemo, model.ui.phase == .ready, UIApplication.shared.applicationState != .active,
              let st = model.ui.status else { return }
        if case .end(let why) = CampPlan.next(st, minPct: minPct, lastSend: lastSend, now: nowMillis()) {
            end(model, why: why, stopClimate: why != CampPlan.driven)
        }
    }

    // MARK: The notification

    /// The notification's buttons. Registered together with the charge-stop one (iOS keeps only the last list it was
    /// given), at launch and when one is set, so the words follow the app's language.
    static func category() -> UNNotificationCategory {
        let again = UNNotificationAction(identifier: CampIds.again, title: tr("Start again"), options: [.authenticationRequired])
        let end = UNNotificationAction(identifier: CampIds.end, title: tr("End camp mode"), options: [.destructive, .authenticationRequired])
        return UNNotificationCategory(identifier: CampIds.category, actions: [again, end], intentIdentifiers: [], options: [])
    }

    private static func register() { ChargeStop.register() }  // registers both lists of buttons

    /** Sets the notification for when the current round should be over (or in a minute, when that has passed). */
    @MainActor
    private func scheduleReminder(at fixed: Int64? = nil) {
        Self.register()
        let at = fixed ?? CampPlan.reminderAt(lastSend: lastSend, roundMin: roundMin, now: nowMillis())
        let content = UNMutableNotificationContent()
        content.title = tr("Camp mode")
        content.body = tr(how == "open"
            ? "LionFlow was closed, so it can't start pre-heating again by itself. Press and hold to start it again."
            : "Pre-heating has probably stopped. Press and hold to start it again.")
        content.sound = .default
        content.categoryIdentifier = CampIds.category
        let when = Calendar.current.dateComponents([.year, .month, .day, .hour, .minute, .second], from: Date(timeIntervalSince1970: Double(at) / 1000))
        let request = UNNotificationRequest(identifier: CampIds.round, content: content,
                                            trigger: UNCalendarNotificationTrigger(dateMatching: when, repeats: false))
        let center = UNUserNotificationCenter.current()
        nextReminder = at
        center.getNotificationSettings { settings in
            let status = settings.authorizationStatus
            let allowed = status == .authorized || status == .provisional
            if allowed { center.add(request) }
            Task { @MainActor in
                self.permission = status
                if !allowed && self.nextReminder == at { self.nextReminder = nil }
            }
        }
    }

    @MainActor
    private func cancelReminder() {
        let center = UNUserNotificationCenter.current()
        center.removePendingNotificationRequests(withIdentifiers: [CampIds.round])
        center.removeDeliveredNotifications(withIdentifiers: [CampIds.round])
        nextReminder = nil
    }

    /// The "Start again" button. Reads the car first and acts only on that fresh status: camp mode may end (driven,
    /// battery at the limit) instead. Then the next notification is set. If the car can't be read, nothing is sent
    /// and a notification says so.
    @MainActor
    func again(_ model: AppModel) async {
        load()
        guard on else { return }
        let sentBefore = lastSend
        let ok = await check(model, wantFresh: true)
        if !ok {
            say(tr("LionFlow couldn't read the car, so pre-heating was not started. Open LionFlow to check."))
            return
        }
        // Opened by the tap, the app is in front and carries on by itself; otherwise the notification does.
        // Still pre-heating (nothing was sent): look again in 5 minutes.
        if on && UIApplication.shared.applicationState != .active {
            scheduleReminder(at: lastSend == sentBefore ? nowMillis() + 5 * 60_000 : nil)
        }
    }

    private func say(_ text: String) {
        let content = UNMutableNotificationContent()
        content.title = tr("Camp mode")
        content.body = tr(text)
        content.sound = .default
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: CampIds.note, content: content, trigger: nil))
    }
}

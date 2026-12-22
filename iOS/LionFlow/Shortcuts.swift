import AppIntents

/// Siri and Shortcuts entry points. An intent runs without UI, so Face ID and the code from `RootView` cannot be
/// asked: every command intent needs the opt-in in Settings › Security first (off by default). The read-only status
/// intent always works. Unlocking is not offered here on purpose.
@available(iOS 16.0, *)
@MainActor
private enum IntentRun {
    /// Sends a command the way the app's buttons do, and waits (up to about 40 s) for its first answer, so the
    /// intent's process isn't ended before the command is out.
    static func command(_ send: (AppModel) -> Void) async -> String {
        let m = AppHolder.shared.model
        guard m.prefs.allowIntentsWithoutConfirm else { return tr("Turn on Siri and Shortcuts in LionFlow's settings first.") }
        guard m.remoteReady else { return tr("Set up remote control first (Settings › Security)") }
        if let busy = m.ui.commandInProgress {
            return tr("Wait until {0} is done").replacingOccurrences(of: "{0}", with: tr(busy))
        }
        // Started from Siri, the app may not have read the car yet: commands need its last status.
        if m.ui.status == nil { await m.refreshInBackground() }
        guard m.ui.status != nil else { return tr("No data yet") }
        m.prewakeForAction()
        m.clearMessage()
        send(m)
        for _ in 0..<80 where m.ui.commandInProgress != nil {
            try? await Task.sleep(nanoseconds: 500_000_000)
        }
        return tr(m.ui.message ?? "Sending…")
    }
}

@available(iOS 16.0, *)
struct PreheatIntent: AppIntent {
    static var title: LocalizedStringResource = "Start pre-heating"
    static var description = IntentDescription("Starts pre-heating the car.")

    @MainActor
    func perform() async throws -> some IntentResult & ProvidesDialog {
        let text = await IntentRun.command { $0.preconditioning(true) }
        return .result(dialog: IntentDialog(stringLiteral: text))
    }
}

@available(iOS 16.0, *)
struct ChargeIntent: AppIntent {
    static var title: LocalizedStringResource = "Charge now"
    static var description = IntentDescription("Starts charging the car now.")

    @MainActor
    func perform() async throws -> some IntentResult & ProvidesDialog {
        let text = await IntentRun.command { $0.charging(true) }
        return .result(dialog: IntentDialog(stringLiteral: text))
    }
}

@available(iOS 16.0, *)
struct LockIntent: AppIntent {
    static var title: LocalizedStringResource = "Lock the car"
    static var description = IntentDescription("Locks the car.")

    @MainActor
    func perform() async throws -> some IntentResult & ProvidesDialog {
        let text = await IntentRun.command { $0.lockCar(true) }
        return .result(dialog: IntentDialog(stringLiteral: text))
    }
}

@available(iOS 16.0, *)
struct CarStatusIntent: AppIntent {
    static var title: LocalizedStringResource = "Battery and range"
    static var description = IntentDescription("Says the car's last known battery or fuel level and range.")

    @MainActor
    func perform() async throws -> some IntentResult & ProvidesDialog {
        let m = AppHolder.shared.model
        guard let st = m.ui.status else {
            return .result(dialog: IntentDialog(stringLiteral: tr("No data yet")))
        }
        let battery = Caps.battery(st)
        let level = (battery ? st.batteryPct : st.fuelPct).map { "\(Int($0)) %" } ?? "—"
        let miles = m.prefs.distanceUnit == "mi"
        let range = (battery ? st.rangeKm : st.fuelRangeKm).map { "\(Int(($0 * (miles ? 0.621371 : 1)).rounded())) " + tr(miles ? "mi" : "km") } ?? "—"
        let text = tr(battery ? "Battery" : "Fuel") + " " + level + " · " + tr("Est. range") + " " + range
        return .result(dialog: IntentDialog(stringLiteral: text))
    }
}

@available(iOS 16.0, *)
struct LionFlowShortcuts: AppShortcutsProvider {
    static var appShortcuts: [AppShortcut] {
        AppShortcut(intent: PreheatIntent(), phrases: ["Pre-heat with \(.applicationName)", "Start pre-heating in \(.applicationName)"])
        AppShortcut(intent: ChargeIntent(), phrases: ["Charge now with \(.applicationName)", "Start charging in \(.applicationName)"])
        AppShortcut(intent: LockIntent(), phrases: ["Lock the car with \(.applicationName)", "Lock my car in \(.applicationName)"])
        AppShortcut(intent: CarStatusIntent(), phrases: ["Battery in \(.applicationName)", "How much battery in \(.applicationName)"])
    }
}

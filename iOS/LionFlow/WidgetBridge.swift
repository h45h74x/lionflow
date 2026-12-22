import Foundation
import Combine
import WidgetKit
import BackgroundTasks
import UIKit

/// Keeps the home-screen widget up to date: each time the car's numbers (or the settings that change how they read)
/// change, the app writes what the widget shows to the shared folder and asks the widget to draw again.
@MainActor
final class WidgetBridge {
    private let model: AppModel
    private var watching: AnyCancellable?
    private var last: WidgetSnapshot?

    init(_ model: AppModel) {
        self.model = model
        last = WidgetShelf.read()
        watching = model.$ui.combineLatest(model.$prefs, model.$parkedAt)
            .debounce(for: .milliseconds(600), scheduler: RunLoop.main)
            .sink { [weak self] _ in self?.update() }
    }

    func update() {
        // Also runs after a background read: alerts come from the same status comparison in both cases.
        CarNotifier.shared.check(model)
        // The charge-stop notification follows every read of the car too (see ChargeStop).
        ChargeStop.shared.sync(model)
        // And the notification at the end of LionFlow's charging times (see ChargeWindowAlert).
        ChargeWindowAlert.shared.sync(model)
        // Camp mode ends in the background too when the car is driven or the battery reaches the limit (see CampMode).
        CampMode.shared.afterRead(model)
        var snap = Self.snapshot(model)
        snap.photoStamp = sharePhoto(model.ui.photoPath)
        if snap == last { return }
        let foreground = UIApplication.shared.applicationState == .active
        // A launch that never got to read the car (locked, loading) must not wipe the widget's last known
        // values: those stay, with their own "Updated … ago". Signing out is the one time they may go.
        let keep = model.ui.phase != .signedOut && !snap.replaces(last ?? WidgetShelf.read())
        // A Live Activity can only be started while the app is in front; a background read may update or end it.
        // With the app in front it follows the app even while the widget keeps its old values, so the activity
        // of the previous car ends when another car is picked.
        if #available(iOS 16.1, *), !keep || foreground { LiveCharge.sync(snap, foreground: foreground) }
        if keep { return }
        last = snap
        if WidgetShelf.write(snap) { WidgetCenter.shared.reloadAllTimelines() }
    }

    /// The photo last copied to the shared folder, so it is only copied again when it changes.
    private var sharedPhoto: String?

    /// Copies the car's photo to the shared folder for the CarPlay widget (at most 800 pixels wide, as a JPEG), or
    /// removes it there when the car has no photo. Returns which photo is there.
    private func sharePhoto(_ stamped: String?) -> String? {
        guard let url = WidgetShelf.photoURL else { return nil }
        if stamped == sharedPhoto, stamped == nil || FileManager.default.fileExists(atPath: url.path) { return stamped }
        sharedPhoto = stamped
        guard let stamped = stamped, let image = UIImage(contentsOfFile: stamped.components(separatedBy: "?")[0]) else {
            try? FileManager.default.removeItem(at: url)
            sharedPhoto = nil
            return nil
        }
        let scale = min(1, 800 / max(image.size.width, 1))
        let size = CGSize(width: (image.size.width * scale).rounded(), height: (image.size.height * scale).rounded())
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        let small = UIGraphicsImageRenderer(size: size, format: format).image { _ in image.draw(in: CGRect(origin: .zero, size: size)) }
        guard let data = small.jpegData(compressionQuality: 0.8), (try? data.write(to: url, options: .atomic)) != nil else {
            sharedPhoto = nil
            return nil
        }
        return stamped
    }

    static func snapshot(_ model: AppModel) -> WidgetSnapshot {
        let ui = model.ui
        let s = model.prefs
        var w = WidgetSnapshot()
        w.name = tr(s.carName)
        w.batteryLabel = tr("Battery")
        w.rangeLabel = tr("Est. range")
        w.carLabel = tr("Car")
        w.outsideLabel = tr("Outside")
        w.noData = tr("No data yet")
        for (key, english) in WidgetSnapshot.english {
            let n = WidgetSnapshot.sampleNumber
            w.ago[key] = tr(english.replacingOccurrences(of: "{n}", with: n)).replacingOccurrences(of: n, with: "{n}")
        }
        switch ui.phase {
        case .signedOut, .loading:
            w.note = tr("Open LionFlow to sign in")
            return w
        default: break
        }
        w.signedIn = true
        guard let st = ui.status else {
            w.note = tr("Tap ↻ to load your car")
            return w
        }
        w.hasData = true
        w.fuel = st.energyType == "Fuel"
        w.charging = st.isCharging
        w.plugged = st.plugged
        w.precond = st.preconditioningOn
        w.battery = st.batteryPct
        w.batteryLabel = tr(w.fuel ? "Fuel" : "Battery")
        if let b = st.batteryPct, b >= 0 { w.batteryText = String(Int(b)) }
        if let r = st.rangeKm, r >= 0 {
            let shown = s.distanceUnit == "mi" ? r * 0.621371 : r
            w.rangeText = "≈" + String(Int(shown.rounded()))
            w.rangeUnit = " " + tr(s.distanceUnit == "mi" ? "mi" : "km")
        }
        let kw = ChargePower.label(st).map { " " + $0 } ?? ""
        if st.isCharging, let left = ChargePower.timeLeft(st), left.0 > 0 {
            let to = left.1.map { " to \($0) %" } ?? ""
            w.chargeLine = tr("Charging\(kw) · \(left.0 / 60) h \(left.0 % 60) min left\(to)")
        } else if st.isCharging {
            w.chargeLine = tr("Charging\(kw)")
        } else {
            // Same words as the app: paused, full, or when it starts.
            w.chargeLine = tr(st.plugged ? chargingLine(st) : "Not charging")
        }
        // The car doesn't report the temperature inside, so "Car" shows whether it is heating.
        w.cabinText = tr(st.preconditioningOn ? "Pre-heating" : "Not heating")
        w.outsideText = (st.outsideTempC ?? ui.weather?.tempC).map { fmtTemp($0, s) } ?? "—"
        if let p = model.parkedAt {
            w.place = p == "@Home" ? tr("Home") : (p.hasPrefix("@") ? String(p.dropFirst()) : p)
        }
        if !w.fuel, let real = realRange(ui) { w.realRangeText = "≈ " + fmtDistance(real.km, s) + " · " + tr("Your driving") }
        w.carTime = st.updatedAtMillis ?? ui.lastRefresh
        w.fetched = ui.lastRefresh
        return w
    }
}

/// Asks iOS to start the app in the background now and then (iOS decides when, often every hour or so) to read the
/// car, so the widget doesn't only change when the app is opened.
enum BackgroundRefresh {
    /// From Info.plist: SideStore and AltStore give the app a bundle id of their own and change this name to match.
    static let id = (Bundle.main.object(forInfoDictionaryKey: "BGTaskSchedulerPermittedIdentifiers") as? [String])?.first
        ?? "no.lionflow.app.refresh"

    static func register(_ model: AppModel, _ widgets: WidgetBridge) {
        BGTaskScheduler.shared.register(forTaskWithIdentifier: id, using: nil) { task in
            schedule()
            let run = BackgroundRun(task)
            // Time up: tell iOS, but don't break off a request: if it is renewing the sign-in, the new key must
            // still be saved (the old one stops working on the server at once).
            task.expirationHandler = { run.finish(false) }
            Task { @MainActor in
                // Only refresh the widget when the car was actually read: a locked launch reads nothing,
                // and updating then would replace what the widget shows with "No data yet".
                if await model.refreshInBackground() { widgets.update() }
                // While the car charges or pre-heats, ask iOS to come back sooner, so the alert at the end isn't late.
                schedule(model.ui.status)
                run.finish(true)
            }
        }
    }

    /// Every 20 minutes at the earliest; 10 while `st` charges or pre-heats (iOS still decides when it really runs).
    static func schedule(_ st: VehicleStatus? = nil) {
        let busy = st?.isCharging == true || st?.preconditioningOn == true
        let request = BGAppRefreshTaskRequest(identifier: id)
        request.earliestBeginDate = Date(timeIntervalSinceNow: busy ? 10 * 60 : 20 * 60)
        try? BGTaskScheduler.shared.submit(request)
    }
}

/** Tells iOS once that the background work is over. */
private final class BackgroundRun: @unchecked Sendable {
    private let task: BGTask
    private let lock = NSLock()
    private var done = false

    init(_ task: BGTask) { self.task = task }

    func finish(_ success: Bool) {
        lock.lock()
        let first = !done
        done = true
        lock.unlock()
        if first { task.setTaskCompleted(success: success) }
    }
}

import CarPlay
import Combine
import UIKit

/// LionFlow in CarPlay, built like LionFlow's start screen in Android Auto as far as CarPlay's templates allow (CarPlay
/// apps can only use Apple's templates: no drawing of their own, and CarPlay shows the time itself). The start
/// screen has the car's photo with its name, battery and range at the top, the same lines as in Android Auto
/// (your own range, charging, doors, outside, pre-heating, odometer, service), then the same tiles: Chargers,
/// Previous trips, Car Info, and a button for each garage door. Pre-heating can be started and stopped, and the car
/// locked.
///
/// Apple has granted LionFlow the CarPlay EV charging and driving task entitlements (in project.yml, and on the app's
/// identifier with Apple, so the provisioning profile carries them).
final class CarPlaySceneDelegate: UIResponder, CPTemplateApplicationSceneDelegate {
    private var controller: CPInterfaceController?
    private var watch: AnyCancellable?
    private var ticker: Timer?
    private let home = CPListTemplate(title: "LionFlow", sections: [])
    private let chargerList = CPListTemplate(title: tr("Chargers"), sections: [])
    private let tripList = CPListTemplate(title: tr("Previous trips"), sections: [])
    /// The car's photo, as read last, with the file it came from, so the same photo is not read again.
    private var photo: (path: String, image: UIImage?)?

    func templateApplicationScene(_ scene: CPTemplateApplicationScene, didConnect interfaceController: CPInterfaceController) {
        controller = interfaceController
        Task { @MainActor in
            let model = AppHolder.shared.model
            self.fill(model)
            interfaceController.setRootTemplate(self.home, animated: false, completion: nil)
            // The screens follow the car, at most every few seconds.
            self.watch = model.$ui
                .throttle(for: .seconds(3), scheduler: RunLoop.main, latest: true)
                .sink { [weak self] _ in Task { @MainActor in self?.fill(model) } }
            // Fresh numbers while CarPlay is on, as in Android Auto (there every 10 seconds; here every minute, to
            // spare the car's wake-ups), and the garage doors' state.
            self.ticker = Timer.scheduledTimer(withTimeInterval: 60, repeats: true) { _ in
                Task { @MainActor in
                    model.refreshNow()
                    for door in GarageDoor.configuredDoors { await door.refresh() }
                }
            }
            model.refreshNow()
            model.loadChargers()
            model.loadTrips()
            for door in GarageDoor.configuredDoors { await door.refresh() }
        }
    }

    func templateApplicationScene(_ scene: CPTemplateApplicationScene, didDisconnectInterfaceController interfaceController: CPInterfaceController) {
        watch = nil
        ticker?.invalidate()
        ticker = nil
        controller = nil
    }

    // MARK: The start screen

    @MainActor private func fill(_ model: AppModel) {
        let ui = model.ui
        let s = model.prefs
        let st = ui.status
        let fuelOnly = st?.energyType == "Fuel"
        var sections: [CPListSection] = []

        // At the top: the car's photo with its name, the battery (or tank) and the range, as the big gauge in
        // Android Auto. Tapping it opens Car Info, as tapping the photo or the gauge does there.
        let level: String = {
            guard let st = st else { return tr("Getting the car's status…") }
            let pct = fuelOnly ? (st.fuelPct ?? st.batteryPct) : st.batteryPct
            return tr(fuelOnly ? "Fuel" : "Battery") + "  " + (pct.map { "\(Int($0.rounded())) %" } ?? "—")
        }()
        let range = st.map { "≈ " + fmtDistance(fuelOnly ? ($0.fuelRangeKm ?? $0.rangeKm) : $0.rangeKm, s) } ?? ""
        let top = CPListItem(text: s.carName + " · " + level, detailText: range, image: carImage(ui))
        top.handler = { [weak self] _, done in Task { @MainActor in self?.openInfo(model); done() } }
        sections.append(CPListSection(items: [top]))

        // The lines under the gauge, in the same order as in Android Auto.
        if let st = st { sections.append(CPListSection(items: lines(st, ui, s))) }

        // The tiles: chargers, previous trips, Car Info, and a button for each garage door.
        var tiles: [CPListItem] = []
        let chargers = CPListItem(text: tr(fuelOnly ? "Fuel stations" : st?.energyType == "Hybrid" ? "Chargers & fuel" : "Chargers"),
                                  detailText: tr("Nearest first"), image: symbol(fuelOnly ? "fuelpump.fill" : "bolt.car.fill", fallback: "bolt.fill"))
        chargers.accessoryType = .disclosureIndicator
        chargers.handler = { [weak self] _, done in Task { @MainActor in self?.push(self?.chargerList); done() } }
        tiles.append(chargers)

        let weekKm: Double? = ui.trips.isEmpty ? nil : ui.trips
            .filter { ($0.startMillis ?? 0) >= Int64(Date().timeIntervalSince1970 * 1000) - 7 * 86_400_000 }
            .reduce(0) { $0 + $1.distanceKm }
        let trips = CPListItem(text: tr("Previous trips"), detailText: weekKm.map { tr("7 days: " + fmtDistance($0, s)) } ?? tr("Loading…"),
                               image: symbol("clock.arrow.circlepath", fallback: "clock.fill"))
        trips.accessoryType = .disclosureIndicator
        trips.handler = { [weak self] _, done in Task { @MainActor in self?.push(self?.tripList); done() } }
        tiles.append(trips)

        let info = CPListItem(text: tr("Car Info"), detailText: st?.odometerKm.map { fmtDistance($0, s) } ?? tr("Details from the car"),
                              image: symbol("gauge", fallback: "speedometer"))
        info.accessoryType = .disclosureIndicator
        info.handler = { [weak self] _, done in Task { @MainActor in self?.openInfo(model); done() } }
        tiles.append(info)

        // One button per garage door, by its name (with two doors, each goes straight to its own question).
        for door in GarageDoor.configuredDoors {
            let label = GarageDoor.label(door.state)
            let item = CPListItem(text: door.title, detailText: label.isEmpty ? nil : tr(label), image: symbol(garageIcon, fallback: "house.fill"))
            item.handler = { [weak self] _, done in Task { @MainActor in self?.askDoor(door, model); done() } }
            tiles.append(item)
        }
        sections.append(CPListSection(items: tiles))

        // What can be done from here: pre-heating and locking.
        var actions: [CPListItem] = []
        if model.remoteReady, let st = st {
            if Caps.climate(st) {
                let on = st.preconditioningOn
                let item = CPListItem(text: tr(on ? "Stop pre-heating" : "Start pre-heating"), detailText: nil, image: symbol("thermometer", fallback: "thermometer"))
                item.handler = { _, done in Task { @MainActor in model.preconditioning(!on); done() } }
                actions.append(item)
            }
            if st.locked == false && model.supports("/Doors") {
                let item = CPListItem(text: tr("Lock"), detailText: nil, image: symbol("lock.fill", fallback: "lock.fill"))
                item.handler = { _, done in Task { @MainActor in model.lockCar(true); done() } }
                actions.append(item)
            }
        }
        if !actions.isEmpty { sections.append(CPListSection(items: actions)) }
        home.updateSections(sections)

        fillChargers(ui, s)
        fillTrips(ui, s)
    }

    /// The lines under the battery in Android Auto: the range from your own driving, charging (and when it is full)
    /// or whether the car is plugged in, the doors, the tank of a plug-in hybrid, outside, pre-heating, the odometer
    /// and the next service.
    @MainActor private func lines(_ st: VehicleStatus, _ ui: UiState, _ s: AppSettings) -> [CPListItem] {
        let fuelOnly = st.energyType == "Fuel"
        var out: [CPListItem] = []
        func line(_ text: String, _ icon: String, _ fallback: String) { out.append(CPListItem(text: text, detailText: nil, image: symbol(icon, fallback: fallback))) }

        if !fuelOnly, let real = realRange(ui) { line("≈ " + fmtDistance(real.km, s) + " · " + tr("Your driving"), "road.lanes", "car.fill") }
        let doors = doorsLine(st)
        let doorIcon = st.locked == false || !st.openDoors.isEmpty ? "lock.open.fill" : "lock.fill"
        if fuelOnly {
            line(doors, doorIcon, "lock.fill")
        } else if st.isCharging {
            line(tr("Charging") + (ChargePower.label(st).map { " · " + $0 } ?? ""), "bolt.fill", "bolt.fill")
            if let rem = st.remainingMinutes, rem > 0 { line(tr("Full in") + " " + duration(rem), "clock.fill", "clock.fill") }
            line(doors, doorIcon, "lock.fill")
        } else {
            line(doors, doorIcon, "lock.fill")
            line(tr(st.chargingStatus == "Finished" ? "Charging complete" : st.plugged ? "Plugged in" : "Not plugged in"), "bolt.fill", "bolt.fill")
        }
        if !fuelOnly, let fuel = st.fuelPct { line(tr("Fuel") + " \(Int(fuel.rounded())) %", "fuelpump.fill", "drop.fill") }
        if let t = st.outsideTempC ?? ui.weather?.tempC { line(fmtTemp(t, s) + " " + tr("outside"), "thermometer", "thermometer") }
        if st.preconditioningOn { line(tr("Pre-heating"), "fanblades.fill", "thermometer") }
        if let odo = st.odometerKm { line(fmtDistance(odo, s), "gauge", "speedometer") }
        if let km = st.kmToService { line(tr("Next service") + " · " + fmtDistance(km, s), "wrench.and.screwdriver.fill", "wrench.fill") }
        if let v = Battery12.reading(st.raw) { line("12 V  " + Battery12.label(v), "minus.plus.batteryblock.fill", "battery.100") }
        return out
    }

    /// "1 h 20 min" / "35 min", as in Android Auto.
    private func duration(_ minutes: Int) -> String {
        minutes >= 60 ? tr("\(minutes / 60) h \(minutes % 60) min") : "\(minutes) min"
    }

    // MARK: Pushed screens

    @MainActor private func push(_ template: CPTemplate?) {
        guard let template = template, let c = controller, c.topTemplate !== template else { return }
        c.pushTemplate(template, animated: true, completion: nil)
    }

    /// Car Info: the car's numbers, as in Android Auto.
    @MainActor private func openInfo(_ model: AppModel) {
        let s = model.prefs
        guard let st = model.ui.status else { return }
        let fuelOnly = st.energyType == "Fuel"
        var rows: [(String, String?)] = [
            ("Last report", st.updatedAtMillis.map { TimeFmt.format($0, "d MMM · HH:mm") }),
            ("Battery", fuelOnly ? nil : st.batteryPct.map { "\(Int($0.rounded())) %" }),
            ("Range", fuelOnly ? nil : st.rangeKm.map { fmtDistance($0, s) }),
            ("Your driving", fuelOnly ? nil : realRange(model.ui).map { "≈ " + fmtDistance($0.km, s) }),
            ("Fuel", (st.fuelPct ?? (fuelOnly ? st.batteryPct : nil)).map { "\(Int($0.rounded())) %" }),
            ("Fuel range", (st.fuelRangeKm ?? (fuelOnly ? st.rangeKm : nil)).map { fmtDistance($0, s) }),
            ("Battery health", fuelOnly ? nil : st.batteryHealthPct.map { "\(Int($0.rounded())) %" }),
            ("Doors", doorsLine(st)),
            ("Outside", (st.outsideTempC ?? model.ui.weather?.tempC).map { fmtTemp($0, s) }),
            ("Odometer", st.odometerKm.map { fmtDistance($0, s) }),
            ("Next service", st.kmToService.map { fmtDistance($0, s) }),
            ("12 V battery", Battery12.reading(st.raw).map(Battery12.label)),
        ]
        rows = rows.filter { $0.1 != nil }
        let items = rows.prefix(10).map { CPInformationItem(title: tr($0.0), detail: $0.1) }
        let info = CPInformationTemplate(title: tr("Car Info"), layout: .twoColumn, items: Array(items), actions: [])
        controller?.pushTemplate(info, animated: true, completion: nil)
    }

    /// The question before a garage door moves: open, close or cancel (open / close or cancel for one-button openers),
    /// as in Android Auto. Nothing moves before one is chosen.
    @MainActor private func askDoor(_ door: GarageDoor, _ model: AppModel) {
        guard let c = controller else { return }
        let state = door.state
        let run: (@escaping @Sendable () async -> String) -> Void = { [weak self] action in
            c.dismissTemplate(animated: true, completion: nil)
            Task { @MainActor in
                let said = await action()
                model.toastText(said)
                self?.tell(said)
                self.map { $0.fill(model) }
            }
        }
        var actions: [CPAlertAction] = []
        if door.oneButton {
            actions.append(CPAlertAction(title: tr("Open / close"), style: .default) { _ in run { await door.toggle() } })
        } else {
            actions.append(CPAlertAction(title: tr("Open"), style: .default) { _ in run { await door.send(true) } })
            actions.append(CPAlertAction(title: tr("Close"), style: .default) { _ in run { await door.send(false) } })
        }
        actions.append(CPAlertAction(title: tr("Cancel"), style: .cancel) { _ in c.dismissTemplate(animated: true, completion: nil) })
        let message = tr(state == .open ? "The door is open. What do you want to do?" : state == .closed ? "The door is closed. What do you want to do?" : "Do you want to open or close the garage door?")
        c.presentTemplate(CPActionSheetTemplate(title: door.title, message: message, actions: actions), animated: true, completion: nil)
    }

    /// A short message on the car's screen (CarPlay has no toasts), gone by itself after a few seconds.
    @MainActor private func tell(_ text: String) {
        guard let c = controller, !text.isEmpty else { return }
        let alert = CPAlertTemplate(titleVariants: [tr(text)], actions: [CPAlertAction(title: "OK", style: .default) { _ in c.dismissTemplate(animated: true, completion: nil) }])
        c.presentTemplate(alert, animated: true, completion: nil)
        DispatchQueue.main.asyncAfter(deadline: .now() + 4) { [weak c] in
            if c?.presentedTemplate === alert { c?.dismissTemplate(animated: true, completion: nil) }
        }
    }

    // MARK: The lists behind the tiles

    @MainActor private func fillChargers(_ ui: UiState, _ s: AppSettings) {
        let maxItems = CPListTemplate.maximumItemCount
        let chargers = ui.chargers.sorted { ($0.distanceM ?? .max) < ($1.distanceM ?? .max) }.prefix(min(maxItems, 20))
        let items = chargers.map { ch -> CPListItem in
            let parts = [ch.distanceM.map { fmtDistance(Double($0) / 1000, s) }, ch.maxKw > 0 ? "\(Int(ch.maxKw)) kW" : nil].compactMap { $0 }
            return CPListItem(text: ch.name, detailText: parts.joined(separator: " · "))
        }
        chargerList.updateSections([CPListSection(items: items.isEmpty ? [CPListItem(text: tr("No chargers found yet"), detailText: nil)] : Array(items))])
    }

    @MainActor private func fillTrips(_ ui: UiState, _ s: AppSettings) {
        let maxItems = CPListTemplate.maximumItemCount
        let trips = ui.trips.sorted { ($0.startMillis ?? 0) > ($1.startMillis ?? 0) }.prefix(min(maxItems, 20))
        let items = trips.map { t -> CPListItem in
            let when = t.startMillis.map { TimeFmt.format($0, "EEE d MMM HH:mm") } ?? ""
            return CPListItem(text: fmtDistance(t.distanceKm, s), detailText: when)
        }
        tripList.updateSections([CPListSection(items: items.isEmpty ? [CPListItem(text: tr("No trips yet"), detailText: nil)] : Array(items))])
    }

    // MARK: Pictures

    /// The car's photo from the phone app as a rounded square (the squircles of Android Auto), else a car symbol.
    @MainActor private func carImage(_ ui: UiState) -> UIImage? {
        guard let stamped = ui.photoPath else { return symbol("car.fill", fallback: "car.fill") }
        if let p = photo, p.path == stamped { return p.image ?? symbol("car.fill", fallback: "car.fill") }
        let path = stamped.components(separatedBy: "?")[0]
        let image = UIImage(contentsOfFile: path).map { rounded($0, side: max(CPListItem.maximumImageSize.width, CPListItem.maximumImageSize.height)) }
        photo = (stamped, image)
        return image ?? symbol("car.fill", fallback: "car.fill")
    }

    /// The photo cut to a square from its middle, with rounded corners.
    private func rounded(_ image: UIImage, side: CGFloat) -> UIImage {
        let size = CGSize(width: side, height: side)
        let format = UIGraphicsImageRendererFormat()
        format.scale = 3
        return UIGraphicsImageRenderer(size: size, format: format).image { _ in
            UIBezierPath(roundedRect: CGRect(origin: .zero, size: size), cornerRadius: side * 0.24).addClip()
            let scale = max(side / image.size.width, side / image.size.height)
            let w = image.size.width * scale, h = image.size.height * scale
            image.draw(in: CGRect(x: (side - w) / 2, y: (side - h) / 2, width: w, height: h))
        }
    }

    /// An SF Symbol, or the older one where this iOS doesn't have it (CarPlay runs from iOS 15).
    private func symbol(_ name: String, fallback: String) -> UIImage? {
        UIImage(systemName: name) ?? UIImage(systemName: fallback)
    }
}

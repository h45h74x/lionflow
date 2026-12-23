import CarPlay
import Combine
import UIKit

/// LionFlow in CarPlay, built like LionFlow's start screen in Android Auto as far as CarPlay allows (CarPlay apps can
/// only use Apple's templates and can't draw a screen of their own; CarPlay shows the time itself). The start screen
/// is a grid of tiles whose pictures LionFlow draws itself, in the look of Android Auto's squircles: the battery in
/// large bold type with its bar (tap: the car's lines, as under the gauge in Android Auto), the car's photo (tap: Car
/// Info), Chargers, Previous trips, a button for each garage door (with its number when there are two), pre-heating,
/// and Lock while the car is unlocked. The car's photo, battery and range also come as a widget for CarPlay's
/// dashboard (Widget/DriveWidget.swift).
///
/// Apple has granted LionFlow the CarPlay EV charging and driving task entitlements (in project.yml, and on the app's
/// identifier with Apple, so the provisioning profile carries them).
final class CarPlaySceneDelegate: UIResponder, CPTemplateApplicationSceneDelegate {
    private var controller: CPInterfaceController?
    private var watch: AnyCancellable?
    private var ticker: Timer?
    private let grid = CPGridTemplate(title: "LionFlow", gridButtons: [])
    /// What the grid's tiles show, so they are only drawn again when something on them changed.
    private var gridKey = ""
    /// The car's lines, behind the battery tile.
    private let home = CPListTemplate(title: tr("Car"), sections: [])
    private let chargerList = CPListTemplate(title: tr("Chargers"), sections: [])
    private let tripList = CPListTemplate(title: tr("Previous trips"), sections: [])
    /// The car's photo, as read last, with the file it came from, so the same photo is not read again.
    private var photo: (path: String, image: UIImage?)?

    func templateApplicationScene(_ scene: CPTemplateApplicationScene, didConnect interfaceController: CPInterfaceController) {
        controller = interfaceController
        Task { @MainActor in
            let model = AppHolder.shared.model
            self.fill(model)
            interfaceController.setRootTemplate(self.grid, animated: false, completion: nil)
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
        fillGrid(model)
    }

    // MARK: The grid of tiles

    /// The start screen's tiles, as in Android Auto: at most 8 (CarPlay's limit for a grid).
    @MainActor private func fillGrid(_ model: AppModel) {
        let ui = model.ui
        let s = model.prefs
        let st = ui.status
        let fuelOnly = st?.energyType == "Fuel"
        let pct: Double? = st.flatMap { fuelOnly ? ($0.fuelPct ?? $0.batteryPct) : $0.batteryPct }
        let range = st.map { "≈ " + fmtDistance(fuelOnly ? ($0.fuelRangeKm ?? $0.rangeKm) : $0.rangeKm, s) } ?? tr("Loading…")
        let doors = GarageDoor.configuredDoors
        let canHeat = model.remoteReady && st.map { Caps.climate($0) } == true
        let heating = st?.preconditioningOn == true
        let canLock = model.remoteReady && st?.locked == false && model.supports("/Doors")
        let charging = st?.isCharging == true

        let key = [pct.map { "\(Int($0.rounded()))" } ?? "-", range, s.carName, ui.photoPath ?? "", fuelOnly ? "f" : "e", charging ? "c" : "",
                   doors.map { $0.title }.joined(separator: "|"), canHeat ? (heating ? "H" : "h") : "", canLock ? "L" : "", fuelOnly ? "" : "ch"].joined(separator: "#")
        if key == gridKey { return }
        gridKey = key

        var buttons: [CPGridButton] = []
        // The battery (or the tank) in large bold type with its bar; under it the range.
        buttons.append(CPGridButton(titleVariants: [range], image: Tile.battery(pct, fuel: fuelOnly, charging: charging)) { [weak self] _ in
            Task { @MainActor in self?.push(self?.home) }
        })
        // The car's photo; under it the car's name. Tapping it opens Car Info, as in Android Auto.
        buttons.append(CPGridButton(titleVariants: [s.carName, tr("Car Info")], image: Tile.photo(carPhoto(ui))) { [weak self] _ in
            Task { @MainActor in self?.openInfo(model) }
        })
        buttons.append(CPGridButton(titleVariants: [tr(fuelOnly ? "Fuel stations" : "Chargers")], image: Tile.icon(fuelOnly ? "fuelpump.fill" : "bolt.car.fill", fallback: "bolt.fill")) { [weak self] _ in
            Task { @MainActor in self?.push(self?.chargerList) }
        })
        buttons.append(CPGridButton(titleVariants: [tr("Previous trips")], image: Tile.icon("clock.arrow.circlepath", fallback: "clock.fill")) { [weak self] _ in
            Task { @MainActor in self?.push(self?.tripList) }
        })
        // A button for each garage door; with two, each with its number, as in Android Auto.
        for door in doors {
            let image = doors.count > 1 ? Tile.garage(door.number) : Tile.icon(garageIcon, fallback: "house.fill")
            buttons.append(CPGridButton(titleVariants: [door.title], image: image) { [weak self] _ in
                Task { @MainActor in self?.askDoor(door, model) }
            })
        }
        if canHeat {
            buttons.append(CPGridButton(titleVariants: [tr(heating ? "Stop pre-heating" : "Start pre-heating"), tr("Pre-heating")],
                                        image: Tile.icon("fanblades.fill", fallback: "thermometer", lit: heating)) { _ in
                Task { @MainActor in model.preconditioning(!heating) }
            })
        }
        if canLock {
            buttons.append(CPGridButton(titleVariants: [tr("Lock")], image: Tile.icon("lock.fill", fallback: "lock.fill")) { _ in
                Task { @MainActor in model.lockCar(true) }
            })
        }
        grid.updateGridButtons(Array(buttons.prefix(8)))
    }

    /// The car's photo from the phone app, whole (for the photo tile).
    @MainActor private func carPhoto(_ ui: UiState) -> UIImage? {
        guard let stamped = ui.photoPath else { return nil }
        if let p = fullPhoto, p.path == stamped { return p.image }
        let image = UIImage(contentsOfFile: stamped.components(separatedBy: "?")[0])
        fullPhoto = (stamped, image)
        return image
    }

    private var fullPhoto: (path: String, image: UIImage?)?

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
            ("Coolant", EngineTemps.coolant(st.raw).map { fmtTemp($0, s) }),
            ("Engine oil", EngineTemps.oil(st.raw).map { fmtTemp($0, s) }),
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

/// The grid's tile pictures, drawn as Android Auto's tiles: rounded squares (squircles) with a dark frosted fill and
/// a thin light edge, the icon in white; the battery in large bold type with its bar; the car's photo filling its
/// tile.
private enum Tile {
    static let side: CGFloat = 120

    private static func draw(_ body: (CGContext, CGRect) -> Void) -> UIImage {
        let rect = CGRect(x: 0, y: 0, width: side, height: side)
        let format = UIGraphicsImageRendererFormat()
        format.scale = 3
        format.opaque = false
        let image = UIGraphicsImageRenderer(size: rect.size, format: format).image { ctx in
            let shape = UIBezierPath(roundedRect: rect.insetBy(dx: 1, dy: 1), cornerRadius: side * 0.28)
            ctx.cgContext.saveGState()
            shape.addClip()
            // The frosted fill: dark, a little lighter at the top.
            let colors = [UIColor(white: 0.2, alpha: 1).cgColor, UIColor(white: 0.09, alpha: 1).cgColor] as CFArray
            if let g = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(), colors: colors, locations: [0, 1]) {
                ctx.cgContext.drawLinearGradient(g, start: .zero, end: CGPoint(x: 0, y: side), options: [])
            }
            body(ctx.cgContext, rect)
            ctx.cgContext.restoreGState()
            UIColor(white: 1, alpha: 0.16).setStroke()
            shape.lineWidth = 1.5
            shape.stroke()
        }
        return image.withRenderingMode(.alwaysOriginal)
    }

    /// The battery's colour by its level, as in Android Auto: red under 10 %, orange under 20 %, else LionFlow's green.
    static func levelColor(_ pct: Double?) -> UIColor {
        guard let p = pct else { return UIColor(white: 0.5, alpha: 1) }
        if p < 10 { return UIColor(red: 1, green: 0.35, blue: 0.32, alpha: 1) }
        if p < 20 { return UIColor(red: 1, green: 0.71, blue: 0.28, alpha: 1) }
        return UIColor(red: 0.78, green: 0.95, blue: 0.42, alpha: 1)
    }

    /// The level in large bold type ("82" with a smaller "%" in the level's colour), the bar under it, and a bolt
    /// (or a pump) above.
    static func battery(_ pct: Double?, fuel: Bool, charging: Bool) -> UIImage {
        draw { _, rect in
            let color = levelColor(pct)
            let num = pct.map { "\(Int(min(max($0, 0), 100).rounded()))" } ?? "–"
            let big = UIFont.systemFont(ofSize: num.count > 2 ? 40 : 48, weight: .bold)
            let small = UIFont.systemFont(ofSize: 22, weight: .bold)
            let text = NSMutableAttributedString(string: num, attributes: [.font: big, .foregroundColor: UIColor.white])
            if pct != nil { text.append(NSAttributedString(string: "%", attributes: [.font: small, .foregroundColor: color])) }
            let size = text.size()
            text.draw(at: CGPoint(x: (rect.width - size.width) / 2, y: rect.height * 0.5 - size.height * 0.62))
            // The bar.
            let barW = rect.width * 0.62, barH: CGFloat = 7
            let bar = CGRect(x: (rect.width - barW) / 2, y: rect.height * 0.72, width: barW, height: barH)
            UIColor(white: 1, alpha: 0.22).setFill()
            UIBezierPath(roundedRect: bar, cornerRadius: barH / 2).fill()
            let f = CGFloat(min(max((pct ?? 0) / 100, 0), 1))
            if f > 0.01 {
                color.setFill()
                UIBezierPath(roundedRect: CGRect(x: bar.minX, y: bar.minY, width: max(barH, barW * f), height: barH), cornerRadius: barH / 2).fill()
            }
            // A bolt while it charges (or a pump for a car that only burns fuel), at the top.
            let mark = fuel ? "fuelpump.fill" : charging ? "bolt.fill" : nil
            if let mark = mark, let icon = UIImage(systemName: mark, withConfiguration: UIImage.SymbolConfiguration(pointSize: 16, weight: .bold))?
                .withTintColor(color, renderingMode: .alwaysOriginal) {
                icon.draw(at: CGPoint(x: (rect.width - icon.size.width) / 2, y: rect.height * 0.12))
            }
        }
    }

    /// The car's photo filling the tile (a car symbol on the dark fill without one).
    static func photo(_ photo: UIImage?) -> UIImage {
        guard let photo = photo else { return icon("car.fill", fallback: "car.fill") }
        return draw { _, rect in
            let scale = max(rect.width / photo.size.width, rect.height / photo.size.height)
            let w = photo.size.width * scale, h = photo.size.height * scale
            photo.draw(in: CGRect(x: (rect.width - w) / 2, y: (rect.height - h) / 2, width: w, height: h))
        }
    }

    /// An SF Symbol in white (in LionFlow's green when `lit`, e.g. while pre-heating), in the middle of the tile.
    static func icon(_ name: String, fallback: String, lit: Bool = false) -> UIImage {
        draw { _, rect in
            let config = UIImage.SymbolConfiguration(pointSize: 46, weight: .semibold)
            let color = lit ? levelColor(100) : UIColor.white
            guard let icon = (UIImage(systemName: name, withConfiguration: config) ?? UIImage(systemName: fallback, withConfiguration: config))?
                .withTintColor(color, renderingMode: .alwaysOriginal) else { return }
            icon.draw(at: CGPoint(x: (rect.width - icon.size.width) / 2, y: (rect.height - icon.size.height) / 2))
        }
    }

    /// A garage (house shape) with the door's number inside, as Android Auto's button for each door.
    static func garage(_ number: Int) -> UIImage {
        draw { _, rect in
            let u = rect.width / 24 * 0.62
            let ox = (rect.width - 24 * u) / 2, oy = (rect.height - 24 * u) / 2
            let roof = UIBezierPath()
            roof.move(to: CGPoint(x: ox + 3 * u, y: oy + 21 * u))
            roof.addLine(to: CGPoint(x: ox + 3 * u, y: oy + 10 * u))
            roof.addLine(to: CGPoint(x: ox + 12 * u, y: oy + 3.5 * u))
            roof.addLine(to: CGPoint(x: ox + 21 * u, y: oy + 10 * u))
            roof.addLine(to: CGPoint(x: ox + 21 * u, y: oy + 21 * u))
            roof.lineWidth = 2 * u
            roof.lineJoinStyle = .round
            roof.lineCapStyle = .round
            UIColor.white.setStroke()
            roof.stroke()
            let font = UIFont.systemFont(ofSize: 11 * u, weight: .bold)
            let text = NSAttributedString(string: "\(number)", attributes: [.font: font, .foregroundColor: UIColor.white])
            let size = text.size()
            text.draw(at: CGPoint(x: ox + 12 * u - size.width / 2, y: oy + 19.5 * u - size.height * 0.8))
        }
    }
}

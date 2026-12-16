import CarPlay
import Combine
import UIKit

/// LionFlow in CarPlay: the car's battery, range and state, the nearest chargers and the last trips, as CarPlay's own
/// lists (CarPlay apps can only use Apple's templates). Pre-heating can be started and stopped, and the car locked.
///
/// CarPlay shows the app only when Apple has granted it a CarPlay entitlement (EV charging), and the entitlement is in
/// LionFlow.entitlements and the provisioning profile. Until then this scene is simply never used.
final class CarPlaySceneDelegate: UIResponder, CPTemplateApplicationSceneDelegate {
    private var controller: CPInterfaceController?
    private var watch: AnyCancellable?
    private let carList = CPListTemplate(title: tr("Car"), sections: [])
    private let chargerList = CPListTemplate(title: tr("Chargers"), sections: [])
    private let tripList = CPListTemplate(title: tr("History"), sections: [])

    func templateApplicationScene(_ scene: CPTemplateApplicationScene, didConnect interfaceController: CPInterfaceController) {
        controller = interfaceController
        Task { @MainActor in
            let model = AppHolder.shared.model
            self.carList.tabImage = UIImage(systemName: "car.fill")
            self.chargerList.tabImage = UIImage(systemName: "bolt.car.fill")
            self.tripList.tabImage = UIImage(systemName: "clock.fill")
            let tabs = CPTabBarTemplate(templates: [self.carList, self.chargerList, self.tripList])
            self.fill(model)
            interfaceController.setRootTemplate(tabs, animated: false, completion: nil)
            // The lists follow the car, at most every few seconds.
            self.watch = model.$ui
                .throttle(for: .seconds(3), scheduler: RunLoop.main, latest: true)
                .sink { [weak self] _ in Task { @MainActor in self?.fill(model) } }
            model.refreshNow()
            model.loadChargers()
            model.loadTrips()
        }
    }

    func templateApplicationScene(_ scene: CPTemplateApplicationScene, didDisconnectInterfaceController interfaceController: CPInterfaceController) {
        watch = nil
        controller = nil
    }

    @MainActor private func fill(_ model: AppModel) {
        let ui = model.ui
        let s = model.prefs
        let st = ui.status

        // The car: battery, ranges, charging, doors, and what can be done from here.
        var facts: [CPListItem] = []
        if let st = st {
            let level = st.batteryPct.map { "\(Int($0)) %" } ?? "—"
            facts.append(CPListItem(text: tr(st.energyType == "Fuel" ? "Fuel" : "Battery") + "  " + level,
                                    detailText: "≈ " + fmtDistance(st.rangeKm, s) + " · " + tr(st.rangeEstimated ? "Range (est.)" : "Range")))
            if let real = realRange(ui) {
                facts.append(CPListItem(text: "≈ " + fmtDistance(real.km, s), detailText: tr("Your driving")))
            }
            facts.append(CPListItem(text: tr(chargingLine(st, s)), detailText: nil))
            if let locked = st.locked { facts.append(CPListItem(text: tr(locked ? "Locked" : "Unlocked"), detailText: nil)) }
            if let v = Battery12.reading(st.raw) { facts.append(CPListItem(text: "12 V  \(Battery12.percent(v)) %", detailText: nil)) }
        } else {
            facts.append(CPListItem(text: tr("Getting the car's status…"), detailText: nil))
        }
        var actions: [CPListItem] = []
        if model.remoteReady, let st = st {
            if Caps.climate(st) {
                let on = st.preconditioningOn
                let item = CPListItem(text: tr(on ? "Stop pre-heating" : "Start pre-heating"), detailText: nil, image: UIImage(systemName: "fan.fill"))
                item.handler = { _, done in Task { @MainActor in model.preconditioning(!on); done() } }
                actions.append(item)
            }
            if st.locked == false && model.supports("/Doors") {
                let item = CPListItem(text: tr("Lock"), detailText: nil, image: UIImage(systemName: "lock.fill"))
                item.handler = { _, done in Task { @MainActor in model.lockCar(true); done() } }
                actions.append(item)
            }
        }
        carList.updateSections([CPListSection(items: facts)] + (actions.isEmpty ? [] : [CPListSection(items: actions)]))

        // The nearest chargers.
        let maxItems = CPListTemplate.maximumItemCount
        let chargers = ui.chargers.sorted { ($0.distanceM ?? .max) < ($1.distanceM ?? .max) }.prefix(min(maxItems, 20))
        let chargerItems = chargers.map { ch -> CPListItem in
            let parts = [ch.distanceM.map { fmtDistance(Double($0) / 1000, s) }, ch.maxKw > 0 ? "\(Int(ch.maxKw)) kW" : nil].compactMap { $0 }
            return CPListItem(text: ch.name, detailText: parts.joined(separator: " · "))
        }
        chargerList.updateSections([CPListSection(items: chargerItems.isEmpty ? [CPListItem(text: tr("No chargers found yet"), detailText: nil)] : Array(chargerItems))])

        // The last trips.
        let trips = ui.trips.sorted { ($0.startMillis ?? 0) > ($1.startMillis ?? 0) }.prefix(min(maxItems, 20))
        let tripItems = trips.map { t -> CPListItem in
            let when = t.startMillis.map { TimeFmt.format($0, "EEE d MMM HH:mm") } ?? ""
            return CPListItem(text: fmtDistance(t.distanceKm, s), detailText: when)
        }
        tripList.updateSections([CPListSection(items: tripItems.isEmpty ? [CPListItem(text: tr("No trips yet"), detailText: nil)] : Array(tripItems))])
    }
}

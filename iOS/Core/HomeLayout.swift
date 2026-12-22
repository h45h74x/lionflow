import Foundation

/// What the home screens show, and in which order: the phone's cards and the watch's rows. Kept as plain lists of
/// ids in the settings, so a part added later simply shows up at the end.
enum HomeLayout {
    /** `needs`: "battery" for parts only cars with a traction battery have, "fuel" for cars with a tank, "climate" for cars LionFlow can pre-heat or cool, "garage" once a garage door is set up, "" for all. */
    struct Item: Equatable {
        let id: String
        let title: String
        var note: String = ""
        var needs: String = ""
    }

    static let phone = [
        Item(id: "warnings", title: "Warnings from the car", note: "Only there when the car reports one"),
        Item(id: "battery", title: "Battery or fuel level"),
        Item(id: "lock", title: "Locked or unlocked"),
        Item(id: "actions", title: "Lock, lights, horn and Find car"),
        Item(id: "parked", title: "Where the car is parked", note: "Address, which way it faces, walking directions"),
        Item(id: "trips", title: "Trips"),
        Item(id: "climate", title: "Climate", needs: "climate"),
        Item(id: "service", title: "Next service"),
        Item(id: "fuel", title: "Fuel this month", note: "Distance, litres and cost", needs: "fuel"),
        Item(id: "charging", title: "Charging", note: "State, speed and limit", needs: "battery"),
        Item(id: "monthCost", title: "Charging this month", note: "Energy and cost, home and away", needs: "battery"),
        Item(id: "cardata", title: "Car data", note: "Odometer, outside temperature, 12 V battery and all the rest"),
    ]
    static let phoneHidden = "charging,monthCost"

    static let watch = [
        Item(id: "distance", title: "Distance today and yesterday"),
        Item(id: "lock", title: "Lock and unlock"),
        Item(id: "flash", title: "Flash the lights"),
        Item(id: "preheat", title: "Pre-heating", needs: "battery"),
        Item(id: "place", title: "Where the car is"),
        Item(id: "doors", title: "Doors and windows"),
        Item(id: "odometer", title: "Odometer"),
        Item(id: "outside", title: "Outside temperature"),
        Item(id: "service", title: "Next service"),
    ]
    static let watchHidden = "doors,odometer,outside,service"

    /// The garage door's card and watch menu (once one is set up: Settings → Integrations). Kept apart from `phone`
    /// and `watch`, which match the Android app's lists as they were when the shared test answers were made.
    static let garagePhone = Item(id: "garage", title: "Garage door", note: "Open or close it from Home", needs: "garage")
    static let garageWatch = Item(id: "garage", title: "Garage door", note: "Open or close it from the watch", needs: "garage")
    static var phoneAll: [Item] { phone + [garagePhone] }
    static var watchAll: [Item] { watch + [garageWatch] }

    /** Android Auto's tiles and lines. Kept so a backup from the Android app keeps its choice; iPhone has no in-car screen. */
    static let carHidden = "odometer,service"

    /** Trips and Climate were one part until they could be shown and moved apart: an order or choice saved then means both. */
    static let tripsClimate = "tripsClimate"

    static func ids(_ csv: String) -> [String] {
        csv.components(separatedBy: ",").map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }
            .flatMap { $0 == tripsClimate ? ["trips", "climate"] : [$0] }
    }
    static func hidden(_ csv: String) -> Set<String> { Set(ids(csv)) }

    /** `all` in the user's `order`; parts the order doesn't mention keep their usual place at the end. */
    static func ordered(_ all: [Item], _ order: String) -> [Item] {
        let o = ids(order)
        func rank(_ item: Item) -> Int {
            if let i = o.firstIndex(of: item.id) { return i }
            return 1000 + (all.firstIndex(of: item) ?? 0)
        }
        // A stable sort, as on Android.
        return all.enumerated().sorted { a, b in
            let ra = rank(a.element), rb = rank(b.element)
            return ra != rb ? ra < rb : a.offset < b.offset
        }.map { $0.element }
    }

    /** The phone's cards to draw, top to bottom. */
    static func phoneCards(_ s: AppSettings) -> [String] {
        let h = hidden(s.homeHidden)
        return ordered(phone, s.homeOrder).map { $0.id }.filter { !h.contains($0) }
    }

    /** `phoneCards` with the parts that came later (the garage door), which is what Home draws. */
    static func phoneCardsAll(_ s: AppSettings) -> [String] {
        let h = hidden(s.homeHidden)
        return ordered(phoneAll, s.homeOrder).map { $0.id }.filter { !h.contains($0) }
    }

    /// The phone's `cards` as Home draws them: Trips and Climate right after each other share one row, each half the
    /// width ("trips+climate", or "climate+trips"); apart, each is a card of its own.
    static func rows(_ cards: [String]) -> [String] {
        var out: [String] = []
        var i = 0
        while i < cards.count {
            let a = cards[i]
            let b = i + 1 < cards.count ? cards[i + 1] : nil
            if (a == "trips" && b == "climate") || (a == "climate" && b == "trips") { out.append("\(a)+\(b!)"); i += 2 } else { out.append(a); i += 1 }
        }
        return out
    }

    /** Moves `id` one step up or down among the parts that apply to this car, and returns the new order. */
    static func move(_ all: [Item], _ order: String, _ id: String, up: Bool, applies: (Item) -> Bool) -> String {
        var list = ordered(all, order)
        guard let i = list.firstIndex(where: { $0.id == id }) else { return order }
        var j = i + (up ? -1 : 1)
        while j >= 0 && j < list.count && !applies(list[j]) { j += up ? -1 : 1 }
        if j < 0 || j >= list.count { return order }
        let item = list.remove(at: i)
        list.insert(item, at: j)
        return list.map { $0.id }.joined(separator: ",")
    }

    static func toggle(_ hiddenCsv: String, _ id: String, show: Bool) -> String {
        var h = ids(hiddenCsv)
        if show { if let i = h.firstIndex(of: id) { h.remove(at: i) } } else if !h.contains(id) { h.append(id) }
        return h.joined(separator: ",")
    }
}

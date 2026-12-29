import SwiftUI

// The trip planner on the Map tab: the address form, the trip options and the finished plan, stop by stop.
// The same screens as in the Android app (ui/screens/TripPlan.kt).

func placeName(_ p: Place) -> String {
    p.detail.isEmpty && (p.name == "Car's position" || p.name == "My position" || p.name == "Where the car was") ? tr(p.name) : p.name
}

private func planDur(_ minutes: Double) -> String {
    let m = max(minutes.roundToInt, 0)
    return m >= 60 ? "\(m / 60) h \(m % 60) min" : "\(m) min"
}

private func planMoney(_ v: Double, _ cur: String) -> String {
    cur == "€" || cur == "£" || cur == "CHF" ? Fmt.fixed(v, 2) + " " + cur : "\(v.roundToInt) \(cur)"
}

private func chargerLine(_ c: PlanCharger, _ s: AppSettings) -> String {
    var bits: [String] = []
    if !c.operator.isEmpty && !c.name.lowercased().contains(c.operator.lowercased()) { bits.append(c.operator) }
    if c.kw > 0 { bits.append("\(c.kw.roundToInt) kW") }
    if let f = c.free { bits.append(tr(c.points >= f && c.points > 0 ? "\(f) of \(c.points) free" : "\(f) free")) }
    bits.append(fmtDistance(c.km, s))
    if let p = c.price { bits.append(Fmt.fixed(p, 2) + " " + c.currency + "/kWh") }
    return bits.joined(separator: " · ")
}

/** Stay steps: 5 min up to 30, 10 min up to 1 h, then 1 h 30 min and half hours (2 h, 2 h 30 min …). */
private func stayMore(_ m: Int) -> Int { m < 30 ? (m / 5 + 1) * 5 : m < 60 ? (m / 10 + 1) * 10 : m < 90 ? 90 : (m / 30 + 1) * 30 }
private func stayLess(_ m: Int) -> Int { max(m <= 30 ? ((m - 1) / 5) * 5 : m <= 60 ? ((m - 1) / 10) * 10 : m <= 90 ? 60 : ((m - 1) / 30) * 30, 0) }
private func stayText(_ m: Int) -> String { m < 60 ? "\(m) min" : m % 60 == 0 ? "\(m / 60)h" : "\(m / 60)h \(m % 60)m" }

private func clockOf(_ ms: Int64) -> String {
    let p = Calendar.current.dateComponents([.hour, .minute], from: Date(timeIntervalSince1970: Double(ms) / 1000))
    return TimeFmt.hm(p.hour ?? 0, p.minute ?? 0)
}

@MainActor private func clockAt(_ p: Planner, _ minutes: Double) -> String { clockOf(p.departMillis() + Int64(minutes.roundToInt) * 60_000) }

/** A grey rounded box, the look of every group of rows in the planner. */
private struct PlanBox<Content: View>: View {
    @Environment(\.lf) private var c
    var color: Color? = nil
    @ViewBuilder var content: () -> Content
    var body: some View {
        VStack(alignment: .leading, spacing: 0) { content() }
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(RoundedRectangle(cornerRadius: 16, style: .continuous).fill(color ?? c.raised))
    }
}

/** A blue line of text that does something when tapped. */
private struct PlanLink: View {
    @Environment(\.lf) private var c
    let text: String
    let action: () -> Void
    var body: some View {
        T(text).font(.system(size: 13, weight: .semibold)).foregroundColor(c.accentInk)
            .padding(.horizontal, 4).padding(.vertical, 6)
            .tap(action)
    }
}

// ---------------- the form: addresses and trip options ----------------

struct PlanForm: View {
    @ObservedObject var p: Planner
    @EnvironmentObject private var model: AppModel
    @Environment(\.lf) private var c
    /// The address being typed: 0 = from, 1 = to, 2.. = a stop on the way, -1 = none.
    @State private var field = -1
    @State private var query = ""
    @FocusState private var typing: Bool
    /// A stop being dragged by its handle to change the order: its place in the list (-1 = none) and how far it went.
    @State private var dragging = -1
    @State private var dragY: CGFloat = 0
    @State private var rowH: CGFloat = 48

    private func open(_ which: Int) {
        field = which
        query = ""
        p.clearSearch()
        typing = true
    }

    private func done() {
        query = ""
        p.clearSearch()
        field = p.to == nil ? 1 : -1
        typing = false
    }

    private func pick(_ place: Place?) {
        if field == 0 { p.from = place } else if field == 1 { p.to = place } else { p.setVia(field - 2, place) }
        done()
    }

    var body: some View {
        let carHere = model.ui.status?.lat != nil
        VStack(alignment: .leading, spacing: 12) {
            HStack(alignment: .center, spacing: 8) {
                addresses(carHere)
                Button(action: { p.swapEnds() }) {
                    LfIcon("arrow.up.arrow.down", c.text2, 18).frame(width: 40, height: 40).background(Circle().fill(c.raised)).contentShape(Circle())
                }
                .buttonStyle(LfPress())
                .accessibilityLabel(Text(verbatim: tr("Swap start and destination")))
            }
            if field >= 0 {
                suggestions(carHere)
                // Nothing typed yet: the saved trips are one tap away.
                if query.trimmingCharacters(in: .whitespaces).count < 2 && field == 1 && p.to == nil && p.busy == nil {
                    SavedTripsList(p: p) { t in typing = false; p.editing = false; p.openTrip(t) }
                }
            } else {
                // First the one thing to do, then the details for those who want them.
                PrimaryButton(p.plan != nil ? "Plan again" : "Plan trip", icon: LfIcons.route, enabled: p.to != nil && p.busy == nil) { p.go() }
                TripOptions(p: p)
                if p.plan == nil && p.busy == nil { SavedTripsList(p: p) { t in p.editing = false; p.openTrip(t) } }
            }
            if let msg = p.busy {
                HStack(spacing: 10) { Busy(); T(msg).font(LfType.small).foregroundColor(c.text2) }
            }
            if let e = p.error { T(e).font(LfType.small).foregroundColor(c.danger).ownHeight() }
        }
        .onAppear { if p.to == nil { field = 1 } }
    }

    private func addresses(_ carHere: Bool) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            AddressRow(icon: LfIcons.car, tint: c.orangeInk, hint: "From", value: p.from.map { placeName($0) } ?? tr(carHere ? "Car's position" : "My position"),
                       active: field == 0, query: $query, typing: $typing, onQuery: { p.search($0) }, onOpen: { open(0) }, onClose: { done() })
            if p.from != nil && field < 0 {
                PlanLink(text: carHere ? "Start from the car's position now" : "Start from my position now") { p.startAtCar() }
            }
            // Stops on the way and the destination: drag one by its handle to change the order.
            let count = p.vias.count + 1
            let canDrag = field < 0 && p.to != nil && !p.vias.isEmpty
            ForEach(0..<count, id: \.self) { pos in
                HStack(spacing: 0) {
                    if canDrag {
                        LfIcon("line.3.horizontal", c.muted, 16)
                            .frame(width: 30, height: 44)
                            .contentShape(Rectangle())
                            .gesture(DragGesture(minimumDistance: 2)
                                .onChanged { g in dragging = pos; dragY = g.translation.height }
                                .onEnded { _ in
                                    let to = dragTarget(count); let from = dragging
                                    dragging = -1; dragY = 0
                                    if from >= 0, to >= 0, to != from { p.moveStop(from, to) }
                                })
                            .accessibilityLabel(Text(verbatim: tr("Drag to change the order")))
                    }
                    stopRow(pos)
                }
                .background(GeometryReader { g in Color.clear.onAppear { rowH = g.size.height } })
                .offset(y: pos == dragging ? dragY : dragShift(pos, count))
                .scaleEffect(pos == dragging ? 1.02 : 1)
                .shadow(color: Color.black.opacity(pos == dragging ? 0.25 : 0), radius: 10, y: 4)
                .zIndex(pos == dragging ? 1 : 0)
            }
            if canDrag { T("Hold and drag a stop to change the order").font(LfType.tiny).foregroundColor(c.muted).padding(.horizontal, 4) }
            if field < 0 && p.vias.count < 3 {
                PlanLink(text: "Add a stop on the way") { p.addVia(); open(p.vias.count + 1) }
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    /// One row of the stops: a stop on the way, or (the last one) the destination.
    @ViewBuilder private func stopRow(_ pos: Int) -> some View {
        if pos < p.vias.count {
            let i = pos
            let v = p.vias[i]
            AddressRow(icon: LfIcons.pin, tint: c.muted, hint: "Via", value: v?.name, active: field == i + 2, query: $query, typing: $typing,
                       onQuery: { p.search($0) }, onOpen: { open(i + 2) }, onClose: { if v == nil { p.removeVia(i) }; done() },
                       onRemove: { p.removeVia(i); done() })
        } else {
            AddressRow(icon: LfIcons.pin, tint: c.accentInk, hint: "Where to?", value: p.to?.name, active: field == 1, query: $query, typing: $typing,
                       onQuery: { p.search($0) }, onOpen: { open(1) }, onClose: { if p.to != nil { done() } else { query = ""; p.clearSearch(); typing = false } })
        }
    }

    /// Where the stop being dragged would land.
    private func dragTarget(_ count: Int) -> Int {
        if dragging < 0 { return -1 }
        return min(max(dragging + Int((dragY / (rowH + 6)).rounded()), 0), count - 1)
    }

    /// While a stop is dragged, the other rows make room for it.
    private func dragShift(_ pos: Int, _ count: Int) -> CGFloat {
        if dragging < 0 || pos == dragging { return 0 }
        let t = dragTarget(count)
        if pos > dragging && pos <= t { return -(rowH + 6) }
        if pos >= t && pos < dragging { return rowH + 6 }
        return 0
    }

    private func suggestions(_ carHere: Bool) -> some View {
        let q = query.trimmingCharacters(in: .whitespaces)
        var rows: [Place] = []
        if q.count < 2 {
            rows = p.saved + p.recent.filter { r in !p.saved.contains { $0.name == r.name && $0.detail == r.detail } }
        } else {
            for place in p.saved.filter({ $0.name.lowercased().contains(q.lowercased()) || $0.detail.lowercased().contains(q.lowercased()) }) + p.results
            where !rows.contains(where: { $0.name == place.name && $0.detail == place.detail }) { rows.append(place) }
        }
        let shown = Array(rows.prefix(8))
        var note: String? = nil
        if q.count >= 2 && rows.isEmpty { note = p.searching ? "Searching…" : "No places found" } else if q.count < 2 && rows.isEmpty { note = "Type an address or a place. Tap the star to save one." }
        return VStack(alignment: .leading, spacing: 0) {
            if field == 0 && q.count < 2 {
                SuggestRow(icon: LfIcons.car, tint: c.orangeInk, name: tr(carHere ? "Car's position" : "My position"), detail: "", saved: nil, onStar: {}, onRemove: nil) { pick(nil) }
            }
            ForEach(Array(shown.enumerated()), id: \.offset) { _, place in
                let isSaved = p.isSaved(place)
                let recentOnly = !isSaved && q.count < 2 && p.recent.contains { $0.name == place.name && $0.detail == place.detail }
                let remove: (() -> Void)? = recentOnly ? { p.removeRecent(place) } : nil
                SuggestRow(icon: LfIcons.pin, tint: c.muted, name: place.name, detail: place.detail, saved: isSaved, onStar: { p.toggleSaved(place) }, onRemove: remove) { pick(place) }
            }
            if let n = note { T(n).font(LfType.small).foregroundColor(c.muted).padding(14) }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(RoundedRectangle(cornerRadius: 16, style: .continuous).fill(c.card))
        .overlay(RoundedRectangle(cornerRadius: 16, style: .continuous).strokeBorder(c.line, lineWidth: 1))
    }
}

private struct AddressRow: View {
    @Environment(\.lf) private var c
    let icon: String
    let tint: Color
    let hint: String
    let value: String?
    let active: Bool
    @Binding var query: String
    var typing: FocusState<Bool>.Binding
    let onQuery: (String) -> Void
    let onOpen: () -> Void
    let onClose: () -> Void
    var onRemove: (() -> Void)? = nil
    /** Moves this stop one place later in the order. */
    var onDown: (() -> Void)? = nil

    var body: some View {
        HStack(spacing: 10) {
            LfIcon(icon, tint, 18)
            if active {
                TextField("", text: $query, prompt: Text(verbatim: tr(hint)))
                    .focused(typing)
                    .disableAutocorrection(true)
                    .submitLabel(.search)
                    .font(LfType.body)
                    .foregroundColor(c.text)
                    .accentColor(c.accentInk)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .onChange(of: query) { q in
                        if q.count > 80 { query = String(q.prefix(80)) }
                        onQuery(q)
                    }
                Button(action: onClose) { LfIcon(LfIcons.close, c.muted, 16).frame(width: 36, height: 36).contentShape(Rectangle()) }
                    .buttonStyle(LfPress())
                    .accessibilityLabel(Text(verbatim: tr("Close")))
            } else {
                Group {
                    if let v = value { Plain(v).foregroundColor(c.text) } else { T(hint).foregroundColor(c.muted) }
                }
                .font(LfType.body).lineLimit(1).frame(maxWidth: .infinity, alignment: .leading)
                if let down = onDown {
                    Button(action: down) { LfIcon("arrow.down", c.muted, 15).frame(width: 34, height: 36).contentShape(Rectangle()) }
                        .buttonStyle(LfPress())
                        .accessibilityLabel(Text(verbatim: tr("Move later")))
                }
                if let remove = onRemove {
                    Button(action: remove) { LfIcon(LfIcons.close, c.muted, 15).frame(width: 34, height: 36).contentShape(Rectangle()) }
                        .buttonStyle(LfPress())
                        .accessibilityLabel(Text(verbatim: tr("Remove")))
                }
            }
        }
        .padding(.horizontal, 12)
        .frame(minHeight: 48)
        .background(RoundedRectangle(cornerRadius: 14, style: .continuous).fill(c.raised))
        .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous).strokeBorder(active ? c.accentInk : Color.clear, lineWidth: 1))
        .contentShape(Rectangle())
        .onTapGesture { if !active { onOpen() } }
    }
}

private struct SuggestRow: View {
    @Environment(\.lf) private var c
    let icon: String
    let tint: Color
    let name: String
    let detail: String
    let saved: Bool?
    let onStar: () -> Void
    let onRemove: (() -> Void)?
    let onClick: () -> Void

    var body: some View {
        HStack(spacing: 10) {
            HStack(spacing: 10) {
                LfIcon(icon, tint, 18)
                VStack(alignment: .leading, spacing: 1) {
                    Plain(name).font(LfType.body).foregroundColor(c.text).lineLimit(1)
                    if !detail.isEmpty { Plain(detail).font(LfType.tiny).foregroundColor(c.muted).lineLimit(1) }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            .frame(minHeight: 48)
            .tap(onClick)
            if let remove = onRemove {
                Button(action: remove) { LfIcon(LfIcons.close, c.muted, 14).frame(width: 36, height: 44).contentShape(Rectangle()) }
                    .buttonStyle(LfPress())
                    .accessibilityLabel(Text(verbatim: tr("Remove")))
            }
            if let s = saved {
                Button(action: onStar) { LfIcon(s ? "star.fill" : "star", s ? c.orangeInk : c.icon, 18).frame(width: 40, height: 44).contentShape(Rectangle()) }
                    .buttonStyle(LfPress())
                    .accessibilityLabel(Text(verbatim: tr(s ? "Remove from saved places" : "Save this place")))
            }
        }
        .padding(.leading, 14)
        .padding(.trailing, 4)
    }
}

/** Stays, round trip, leave time and battery numbers: folded away behind one line that says what they are set to. */
struct TripOptions: View {
    @ObservedObject var p: Planner
    @Environment(\.lf) private var c
    @State private var show = false

    var body: some View {
        let bits = [p.roundTrip ? tr("Round trip") : nil, tr("Start with") + " \(p.startNow()) %", tr("Never below") + " \(p.minPct) %", tr("Charge to") + " \(p.targetPct) %"]
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                VStack(alignment: .leading, spacing: 2) {
                    T("Trip options").font(LfType.label).foregroundColor(c.text)
                    if !show { Plain(bits.compactMap { $0 }.joined(separator: " · ")).font(LfType.tiny).foregroundColor(c.muted).lineLimit(2) }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                LfIcon(show ? "chevron.up" : "chevron.down", c.muted, 16)
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 10)
            .background(RoundedRectangle(cornerRadius: 16, style: .continuous).fill(c.raised))
            .tap { show.toggle() }
            if show {
                ViaStays(p: p)
                BatteryOptions(p: p)
            }
        }
    }
}

/** Trips saved earlier: tap one to see it on the map, the cross deletes it. */
struct SavedTripsList: View {
    @ObservedObject var p: Planner
    @EnvironmentObject private var model: AppModel
    @Environment(\.lf) private var c
    var title = true
    let onOpen: (SavedTrip) -> Void

    var body: some View {
        if !p.savedTrips.isEmpty {
            VStack(alignment: .leading, spacing: 8) {
                if title { T("Saved trips").font(LfType.label).foregroundColor(c.text).padding(.leading, 4).padding(.top, 8) }
                PlanBox {
                    ForEach(p.savedTrips) { t in
                        HStack(spacing: 0) {
                            HStack(spacing: 10) {
                                LfIcon(LfIcons.route, c.accentInk, 18)
                                VStack(alignment: .leading, spacing: 1) {
                                    Plain(t.name).font(LfType.body).foregroundColor(c.text).lineLimit(1)
                                    Plain(fmtDistance(t.totalKm, model.prefs) + " · " + tr(t.stops == 0 ? "no charging stops" : t.stops == 1 ? "1 charging stop" : "\(t.stops) charging stops"))
                                        .font(LfType.tiny).foregroundColor(c.muted).lineLimit(1)
                                }
                                .frame(maxWidth: .infinity, alignment: .leading)
                            }
                            .frame(minHeight: 48)
                            .tap { onOpen(t) }
                            Button(action: { p.deleteTrip(t.id) }) { LfIcon(LfIcons.close, c.muted, 14).frame(width: 44, height: 44).contentShape(Rectangle()) }
                                .buttonStyle(LfPress())
                                .accessibilityLabel(Text(verbatim: tr("Delete")))
                        }
                        .padding(.leading, 14)
                        .padding(.trailing, 4)
                    }
                }
            }
        }
    }
}

private struct OptionRow: View {
    @Environment(\.lf) private var c
    let label: String
    let value: String
    let onMinus: () -> Void
    let onPlus: () -> Void
    var body: some View {
        HStack(spacing: 0) {
            T(label).font(LfType.body).foregroundColor(c.text2).lineLimit(1).frame(maxWidth: .infinity, alignment: .leading)
            StepButton(icon: "minus", label: "Less", action: onMinus)
            Plain(value).font(LfType.label).foregroundColor(c.text).frame(minWidth: 64)
            StepButton(icon: LfIcons.plus, label: "More", action: onPlus)
        }
        .padding(.leading, 14)
        .padding(.trailing, 4)
    }
}

private struct StepButton: View {
    @Environment(\.lf) private var c
    let icon: String
    let label: String
    let action: () -> Void
    var body: some View {
        Button(action: action) { LfIcon(icon, c.accentInk, 16).frame(width: 40, height: 44).contentShape(Rectangle()) }
            .buttonStyle(LfPress())
            .accessibilityLabel(Text(verbatim: tr(label)))
    }
}

/** How long to stay at each stop on the way. */
private struct ViaStays: View {
    @ObservedObject var p: Planner
    var body: some View {
        let rows = Array(p.vias.enumerated()).filter { $0.element != nil }
        if !rows.isEmpty {
            PlanBox {
                ForEach(rows, id: \.offset) { i, v in
                    let m = i < p.stays.count ? p.stays[i] : 0
                    let name = v.map { placeName($0) } ?? ""
                    OptionRow(label: "Stay at \(name)", value: stayText(m), onMinus: { p.setStay(i, stayLess(m)) }, onPlus: { p.setStay(i, stayMore(m)) })
                }
            }
            .padding(.vertical, 4)
        }
    }
}

/** Round trip, when to leave, start charge, the lowest the battery may go, and how full to charge at a stop. */
private struct BatteryOptions: View {
    @ObservedObject var p: Planner
    @Environment(\.lf) private var c
    @State private var pickTime = false

    private var leaveText: String {
        guard let dep = p.departAt, dep > nowMillis() else { return tr("Now") }
        let d = Date(timeIntervalSince1970: Double(dep) / 1000)
        if Calendar.current.isDateInToday(d) { return clockOf(dep) }
        let f = DateFormatter()
        f.locale = L10n.locale
        f.dateFormat = "EEE"
        return f.string(from: d) + " " + clockOf(dep)
    }

    var body: some View {
        let start = p.startNow()
        PlanBox {
            HStack {
                VStack(alignment: .leading, spacing: 1) {
                    T("Round trip").font(LfType.body).foregroundColor(c.text2)
                    T("Drive back to the start afterwards").font(LfType.tiny).foregroundColor(c.muted)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                LfToggle(on: p.roundTrip, label: "Round trip") { p.setRound($0) }
            }
            .padding(.horizontal, 14)
            .frame(minHeight: 52)
            if p.roundTrip {
                let m = p.destStay
                OptionRow(label: p.to.map { "Stay at \(placeName($0))" } ?? "Stay at the destination", value: stayText(m),
                          onMinus: { p.changeDestStay(stayLess(m)) }, onPlus: { p.changeDestStay(stayMore(m)) })
            }
            HStack {
                T("Leave at").font(LfType.body).foregroundColor(c.text2).frame(maxWidth: .infinity, alignment: .leading)
                Plain(leaveText).font(LfType.label).foregroundColor(c.accentInk)
            }
            .padding(.horizontal, 14)
            .frame(minHeight: 48)
            .tap { pickTime = true }
            OptionRow(label: p.startPct == nil ? "Start with (car now)" : "Start with", value: "\(start) %",
                      onMinus: { p.setStart(((start - 1) / 5) * 5) }, onPlus: { p.setStart((start / 5 + 1) * 5) })
            if p.startPct != nil {
                T("Use the car's battery % now").font(.system(size: 13, weight: .semibold)).foregroundColor(c.accentInk)
                    .padding(.horizontal, 14).padding(.bottom, 8)
                    .tap { p.setStart(nil) }
            }
            OptionRow(label: "Never below", value: "\(p.minPct) %", onMinus: { p.setMin(p.minPct - 5) }, onPlus: { p.setMin(p.minPct + 5) })
            OptionRow(label: "Charge to", value: "\(p.targetPct) %", onMinus: { p.setTarget(p.targetPct - 5) }, onPlus: { p.setTarget(p.targetPct + 5) })
            // The car's top charging speed: worked out from its fast charges, or set by hand (e.g. "my car does 100 kW").
            OptionRow(label: "Top charging speed",
                      value: p.userKw > 0 ? "\(p.userKw) kW" : p.carKw > 0 ? tr("Auto ({0} kW)").replacingOccurrences(of: "{0}", with: "\(p.carKw.roundToInt)") : tr("Auto"),
                      onMinus: { p.stepKw(false) }, onPlus: { p.stepKw(true) })
            if p.userKw > 0 {
                T("Work it out from my fast charges").font(.system(size: 13, weight: .semibold)).foregroundColor(c.accentInk)
                    .padding(.horizontal, 14).padding(.bottom, 8)
                    .tap { p.setKw(0) }
            }
        }
        .padding(.vertical, 4)
        .sheet(isPresented: $pickTime) {
            DepartSheet(current: p.departAt.flatMap { $0 > nowMillis() ? $0 : nil }, onSet: { p.setDepart($0); pickTime = false }, onClose: { pickTime = false })
        }
    }
}

/** Pick the day (today and the next six) and the time to leave, or "Now". */
private struct DepartSheet: View {
    @Environment(\.lf) private var c
    let onSet: (Int64?) -> Void
    let onClose: () -> Void
    @State private var time: Date

    init(current: Int64?, onSet: @escaping (Int64?) -> Void, onClose: @escaping () -> Void) {
        self.onSet = onSet
        self.onClose = onClose
        _time = State(initialValue: current.map { Date(timeIntervalSince1970: Double($0) / 1000) } ?? Date().addingTimeInterval(15 * 60))
    }

    var body: some View {
        let past = time <= Date()
        VStack(spacing: 14) {
            T("Leave at").font(LfType.stat).foregroundColor(c.text)
            DatePicker("", selection: $time, in: Date()...Date().addingTimeInterval(6 * 86_400), displayedComponents: [.date, .hourAndMinute])
                .datePickerStyle(WheelDatePickerStyle())
                .labelsHidden()
                .environment(\.locale, L10n.locale)
            if past { T("That time has passed. Pick a later time or a later day.").font(LfType.tiny).foregroundColor(c.danger) }
            HStack(spacing: 18) {
                Button(action: { onSet(nil) }) { T("Now").font(LfType.label).foregroundColor(c.accentInk) }
                Spacer()
                Button(action: onClose) { T("Cancel").foregroundColor(c.muted) }
                Button(action: { onSet(Int64(time.timeIntervalSince1970 * 1000)) }) { T("Set").font(LfType.label).foregroundColor(past ? c.muted : c.accentInk) }
                    .disabled(past)
            }
        }
        .padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(c.bg.ignoresSafeArea())
    }
}

// ---------------- the result: summary and stops ----------------

struct PlanResult: View {
    @ObservedObject var p: Planner
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var platform: Platform
    @Environment(\.lf) private var c
    /** On phones the trip options sit under the stops; on big screens they are in the form above. */
    let options: Bool
    let onShow: (Double, Double) -> Void
    @State private var askSave = false
    @State private var savedFor: Double? = nil

    var body: some View {
        if let plan = p.plan {
            VStack(alignment: .leading, spacing: 12) {
                summary(plan)
                if p.planVias.count > (p.planRound ? 1 : 0) { T("Drag a stop on the way on the map to move it").font(LfType.tiny).foregroundColor(c.muted) }
                if p.alts.count > 1 { AltChooser(p: p) }
                if !p.ferryInfo.isEmpty { FerryRows(p: p) }
                if !plan.ok { cannot(plan) }
                // On big screens the form above already says what is going on.
                if options, let msg = p.busy { HStack(spacing: 10) { Busy(); T(msg).font(LfType.small).foregroundColor(c.text2) } }
                if options, let e = p.error { T(e).font(LfType.small).foregroundColor(c.danger).ownHeight() }
                stops(plan)
                if options { TripOptions(p: p) }
                buttons(plan)
                notes(plan)
            }
        }
    }

    private func summary(_ plan: Plan) -> some View {
        let charging = plan.stops.filter { $0.kwh > 0.01 }.count
        var bits = [fmtDistance(plan.totalKm, model.prefs), tr(charging == 0 ? "No charging needed" : charging == 1 ? "1 stop" : "\(charging) stops")]
        if plan.chargeMin > 0 { bits.append(tr("\(planDur(Double(plan.chargeMin))) charging")) }
        return VStack(alignment: .leading, spacing: 6) {
            HStack(alignment: .lastTextBaseline) {
                Plain(planDur(plan.totalMin)).font(LfType.display(26)).foregroundColor(c.text).frame(maxWidth: .infinity, alignment: .leading)
                if plan.ok { T("Arrive " + clockAt(p, plan.totalMin + Double(p.farStay))).font(LfType.label).foregroundColor(c.text2) }
            }
            Plain(bits.joined(separator: " · ")).font(LfType.small).foregroundColor(c.muted)
            if plan.ok {
                HStack(spacing: 8) {
                    PlanTag(text: tr("Arrive with \(plan.arrivePct.roundToInt) %"), bg: c.okBg, fg: c.okText, line: nil)
                    if let cost = plan.cost { PlanTag(text: "≈ " + planMoney(cost, plan.currency) + (plan.unpriced > 0 ? " +" : ""), bg: c.card, fg: c.text2, line: c.line2) }
                }
            }
        }
    }

    private func cannot(_ plan: Plan) -> some View {
        T(p.startNow() <= p.minPct ? "The start charge is at or below your minimum. Start with more, or lower the minimum."
            : "No fast charger within reach after \(fmtDistance(plan.failKm, model.prefs)). Lower the minimum, raise Charge to, charge more before, or pick a charger on the map.")
            .font(LfType.small).foregroundColor(c.text).ownHeight()
            .padding(12)
            .frame(maxWidth: .infinity, alignment: .leading)
            .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous).strokeBorder(c.danger, lineWidth: 1))
    }

    /** One thing along the way: a charging stop, or a place the user asked to pass through. */
    private enum Leg: Identifiable {
        case via(Int, Place, Int)
        case stop(Int, Stop)
        var id: String {
            switch self {
            case .via(let n, _, _): return "via\(n)"
            case .stop(_, let st): return "stop" + st.charger.id
            }
        }
    }

    /** Charging stops and the places the user asked to pass through, in the order they come along the road. */
    private func legs(_ plan: Plan) -> [Leg] {
        var vias: [(Place, Double, Int, Int)] = []
        if let rt = p.route {
            for (k, v) in p.planVias.enumerated() { vias.append((v, rt.km[Geo.project(rt, v.lat, v.lon).idx], k < p.planStays.count ? p.planStays[k] : 0, k)) }
            vias = stableSorted(vias) { $0.1 < $1.1 }
        }
        var out: [Leg] = []
        var vi = 0
        for (i, st) in plan.stops.enumerated() {
            while vi < vias.count && vias[vi].1 <= st.charger.km { out.append(.via(vias[vi].3, vias[vi].0, vias[vi].2)); vi += 1 }
            out.append(.stop(i + 1, st))
        }
        while vi < vias.count { out.append(.via(vias[vi].3, vias[vi].0, vias[vi].2)); vi += 1 }
        return out
    }

    @ViewBuilder private func stops(_ plan: Plan) -> some View {
        if let from = p.planFrom {
            EndRow(dot: c.orangeInk, name: placeName(from), detail: from.detail, pct: "\(p.startNow()) %", time: nil) { onShow(from.lat, from.lon) }
        }
        ForEach(legs(plan)) { leg in
            switch leg {
            case .via(let n, let v, let stay): ViaRow(p: p, v: v, stay: stay, last: n == p.planVias.count - 1, onShow: onShow)
            case .stop(let n, let st): StopCard(p: p, n: n, st: st, onShow: onShow)
            }
        }
        if let to = p.planTo {
            EndRow(dot: c.accentInk, name: placeName(to), detail: to.detail, pct: plan.ok ? "\(plan.arrivePct.roundToInt) %" : "—", time: backLine(plan)) { onShow(to.lat, to.lon) }
        }
    }

    /** On a round trip: how long the drive back takes (from leaving the destination). */
    private func backLine(_ plan: Plan) -> String? {
        guard p.planRound, let d = p.planVias.last, let there = p.minutesTo(d.lat, d.lon) else { return nil }
        return tr("Back: {0}").replacingOccurrences(of: "{0}", with: planDur(plan.totalMin - there)) + " · " +
            tr("arrive {0}").replacingOccurrences(of: "{0}", with: clockAt(p, plan.totalMin + Double(p.farStay)))
    }

    @ViewBuilder private func buttons(_ plan: Plan) -> some View {
        if plan.ok {
            let saved = savedFor == plan.totalMin
            SecondaryButton(saved ? "Trip saved" : "Save trip") { if !saved { askSave = true } }
                .confirmationDialog(Text(verbatim: tr("Save trip")), isPresented: $askSave, titleVisibility: .visible) {
                    Button(tr("Exactly as planned now")) { if p.saveTrip(true) { savedFor = plan.totalMin } }
                    Button(tr("Plan again when opened")) { if p.saveTrip(false) { savedFor = plan.totalMin } }
                    Button(tr("Cancel"), role: .cancel) {}
                } message: {
                    Text(verbatim: tr("Exactly as planned now") + ": " + tr("Opens at once with this route, these stops, times and battery %.") + "\n\n" +
                        tr("Plan again when opened") + ": " + tr("Keeps the places. Opening it plans again from the car's position and battery % at that time."))
                }
        }
        if plan.ok, let google = p.googleMapsUrl() {
            // Navigation with the charging stops (and the places on the way) as stops. Apple Maps takes one stop at a time.
            SecondaryButton("Navigate in Google Maps") { platform.openUrl(google) }
            if let apple = p.appleMapsUrl() {
                SecondaryButton(apple.firstStop ? "Navigate to the first stop in Apple Maps" : "Navigate in Apple Maps") { platform.openUrl(apple.url) }
            }
        }
        if p.changed { PlanLink(text: "Undo my changes to the stops") { p.resetStops() } }
    }

    @ViewBuilder private func notes(_ plan: Plan) -> some View {
        Group {
            T(p.model.trips > 0 ? "Battery use is worked out from your \(p.model.trips) longest trips (\(Fmt.fixed(p.model.at(90.0), 1)) kWh/100 km at 90 km/h)."
                : "Battery use is a typical figure until LionFlow has your trips.")
            ForEach(conditionLines(), id: \.self) { T($0) }
            T(p.userKw > 0 ? "Charging time uses the top speed you set (\(p.userKw) kW)."
                : p.fitCount > 0 ? "Charging time matches your last \(p.fitCount) fast charges (top speed about \(p.carKw.roundToInt) kW)."
                : "Charging time is a typical figure until LionFlow has seen your fast charges.")
            if plan.stops.contains(where: { $0.cost != nil }) { T("Prices are the usual drop-in prices (checked \(p.pricesAsOf)), not live prices.") }
        }
        .font(LfType.tiny).foregroundColor(c.muted).ownHeight()
        T("Map: Apple Maps · Chargers © OpenStreetMap contributors · Route: OSRM, Valhalla (FOSSGIS) · Address search: Photon").font(.system(size: 10)).foregroundColor(c.muted).ownHeight()
            .tap { platform.openUrl("https://www.openstreetmap.org/copyright") }
    }

    private func conditionLines() -> [String] {
        guard let rt = p.route else { return [] }
        guard let cd = rt.conditions else { return ["Hills, wind and temperature are not counted (the forecast could not be fetched)."] }
        let hills = "Hills (\(cd.climbM.roundToInt) m up, \(cd.descentM.roundToInt) m down, with regeneration downhill)"
        let forecast = "Forecast along the route: \((cd.tMin ?? 0).roundToInt) to \((cd.tMax ?? 0).roundToInt) °C, wind up to \((cd.windMax ?? 0).roundToInt) m/s."
        if cd.hasHills && cd.hasWeather { return [hills + ", wind and temperature along the route are included.", forecast] }
        if cd.hasHills { return [hills + " are included. No forecast for wind and temperature (too far ahead, or not available)."] }
        return [forecast]
    }
}

private struct PlanTag: View {
    let text: String
    let bg: Color
    let fg: Color
    let line: Color?
    var body: some View {
        Plain(text).font(.system(size: 13, weight: .semibold)).foregroundColor(fg)
            .padding(.horizontal, 10).padding(.vertical, 5)
            .background(Capsule().fill(bg))
            .overlay(Capsule().strokeBorder(line ?? Color.clear, lineWidth: 1))
    }
}

private struct EndRow: View {
    @Environment(\.lf) private var c
    let dot: Color
    let name: String
    let detail: String
    let pct: String
    let time: String?
    let onClick: () -> Void
    var body: some View {
        HStack(spacing: 12) {
            Circle().fill(dot).frame(width: 12, height: 12).frame(width: 28)
            VStack(alignment: .leading, spacing: 1) {
                Plain(name).font(LfType.label).foregroundColor(c.text).lineLimit(1)
                if let t = time { Plain(t).font(.system(size: 12, weight: .semibold)).foregroundColor(c.accentInk).lineLimit(1) }
                if !detail.isEmpty { Plain(detail).font(LfType.tiny).foregroundColor(c.muted).lineLimit(1) }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            Plain(pct).font(LfType.label).foregroundColor(c.text2)
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 6)
        .tap(onClick)
    }
}

/** A stop on the way. With a stay, a fast charger within 1 km is suggested: charge while you are there. */
private struct ViaRow: View {
    @ObservedObject var p: Planner
    @EnvironmentObject private var model: AppModel
    @Environment(\.lf) private var c
    let v: Place
    let stay: Int
    /** The last place on the way: on a round trip that is the destination. */
    let last: Bool
    let onShow: (Double, Double) -> Void

    private var tag: String {
        let dest = p.planRound && last
        var pct: Double? = nil
        if let r = p.route, let soc = p.plan?.socAt { let i = Geo.project(r, v.lat, v.lon).idx; if i < soc.count { pct = soc[i] } }
        return tr(dest ? "Destination" : "Via") + (stay > 0 ? " · \(stay) min" : "") + (pct.map { " · \($0.roundToInt) %" } ?? "")
    }

    private var nearby: (PlanCharger, Double)? {
        if stay <= 0 { return nil }
        var best: (PlanCharger, Double)? = nil
        for ch in p.chargers {
            let d = Geo.km(v.lat, v.lon, ch.lat, ch.lon)
            if d < 1.0 && (best == nil || d < best!.1) { best = (ch, d) }
        }
        guard let b = best, p.plan?.stops.contains(where: { $0.charger.id == b.0.id }) != true else { return nil }   // already a charging stop
        return b
    }

    var body: some View {
        let arrive = p.minutesTo(v.lat, v.lon).map { planDur($0) + " · " + tr("arrive {0}").replacingOccurrences(of: "{0}", with: clockAt(p, $0)) }
        EndRow(dot: p.planRound && last ? c.accentInk : c.muted, name: placeName(v), detail: v.detail, pct: tag, time: arrive) { onShow(v.lat, v.lon) }
        if let near = nearby {
            VStack(alignment: .leading, spacing: 6) {
                T("Charge while you stay: \(near.0.name) (\(fmtDistance(near.1, model.prefs)) away)").font(LfType.small).foregroundColor(c.okText).ownHeight()
                T("Charge there for \(stay) min").font(.system(size: 13, weight: .semibold)).foregroundColor(c.accentInk)
                    .tap { p.chargeDuringStay(near.0.id, stay) }
            }
            .padding(12)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(RoundedRectangle(cornerRadius: 14, style: .continuous).fill(c.okBg))
        }
    }
}

private struct PlanStepper: View {
    @Environment(\.lf) private var c
    let label: String
    let value: String
    let onMinus: () -> Void
    let onPlus: () -> Void
    var body: some View {
        VStack(spacing: 0) {
            T(label).font(LfType.tiny).foregroundColor(c.muted).padding(.top, 6)
            HStack(spacing: 0) {
                StepButton(icon: "minus", label: "Less", action: onMinus)
                Plain(value).font(LfType.label).foregroundColor(c.text).lineLimit(1).minimumScaleFactor(0.7).frame(maxWidth: .infinity)
                StepButton(icon: LfIcons.plus, label: "More", action: onPlus)
            }
        }
        .frame(maxWidth: .infinity)
        .background(RoundedRectangle(cornerRadius: 12, style: .continuous).fill(c.card))
    }
}

private struct StopCard: View {
    @ObservedObject var p: Planner
    @EnvironmentObject private var model: AppModel
    @Environment(\.lf) private var c
    let n: Int
    let st: Stop
    let onShow: (Double, Double) -> Void
    @State private var others = false

    var body: some View {
        let ch = st.charger
        let arrive = st.arrivePct.roundToInt
        let leave = st.leavePct.roundToInt
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 12) {
                HStack(spacing: 12) {
                    Plain("\(n)").font(.system(size: 14, weight: .semibold)).foregroundColor(c.onAccent).frame(width: 28, height: 28).background(Circle().fill(c.accent))
                    VStack(alignment: .leading, spacing: 1) {
                        Plain(ch.name).font(LfType.label).foregroundColor(c.text).lineLimit(1)
                        Plain(chargerLine(ch, model.prefs)).font(LfType.tiny).foregroundColor(c.muted).lineLimit(1)
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
                .tap { onShow(ch.lat, ch.lon) }
                Button(action: { p.removeStop(ch.id) }) { LfIcon(LfIcons.close, c.muted, 16).frame(width: 36, height: 36).contentShape(Rectangle()) }
                    .buttonStyle(LfPress())
                    .accessibilityLabel(Text(verbatim: tr("Remove this stop")))
            }
            HStack {
                Plain("\(arrive) % → \(leave) %").font(LfType.display(18)).foregroundColor(c.text).frame(maxWidth: .infinity, alignment: .leading)
                if let cost = st.cost {
                    if cost > 0.5 { Plain("≈ " + planMoney(cost, ch.currency)).font(LfType.small).foregroundColor(c.text2) }
                } else if st.kwh > 0.01 {
                    T("Price unknown").font(LfType.small).foregroundColor(c.muted)
                }
            }
            HStack(spacing: 8) {
                PlanStepper(label: "Charge to", value: "\(leave) %",
                            onMinus: { p.chargeTo(ch.id, max(((leave - 1) / 5) * 5, Int(st.arrivePct.rounded(.up)))) },
                            onPlus: { p.chargeTo(ch.id, min((leave / 5 + 1) * 5, 100)) })
                PlanStepper(label: "Break", value: "\(st.minutes) min", onMinus: { p.stayFor(ch.id, st.minutes - 5) }, onPlus: { p.stayFor(ch.id, (st.minutes / 5 + 1) * 5) })
            }
            if !st.alternatives.isEmpty {
                T(others ? "Hide other chargers" : "Choose another charger").font(.system(size: 13, weight: .semibold)).foregroundColor(c.accentInk)
                    .tap { others.toggle() }
                if others {
                    ForEach(st.alternatives) { a in
                        VStack(alignment: .leading, spacing: 1) {
                            Plain(a.name).font(LfType.body).foregroundColor(c.text).lineLimit(1)
                            Plain(chargerLine(a, model.prefs)).font(LfType.tiny).foregroundColor(c.muted).lineLimit(1)
                        }
                        .padding(.horizontal, 12).padding(.vertical, 8)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .background(RoundedRectangle(cornerRadius: 12, style: .continuous).fill(c.card))
                        .tap { others = false; p.swapStop(ch.id, a.id) }
                    }
                }
            }
        }
        .padding(12)
        .background(RoundedRectangle(cornerRadius: 18, style: .continuous).fill(c.raised))
    }
}

/** A charger tapped on the map while planning: add it as a stop, or take it out. */
/**
 * A place the user held a finger on, on the map: its address, a star to keep it, and what to do with it. The name is
 * empty while the address is being found; everything works from the first moment.
 */
struct PlaceCard: View {
    @ObservedObject var p: Planner
    @EnvironmentObject private var platform: Platform
    @Environment(\.lf) private var c
    let place: Place
    let onPlan: (() -> Void)?
    let onAddStop: (() -> Void)?
    let onClose: () -> Void

    var body: some View {
        let waiting = place.name.isEmpty
        let at = "\(Fmt.fixed(place.lat, 6)),\(Fmt.fixed(place.lon, 6))"
        VStack(alignment: .leading, spacing: 10) {
            HStack(alignment: .top, spacing: 4) {
                Plain(waiting ? tr("Finding the address…") : place.name).font(.system(size: 17, weight: .semibold)).foregroundColor(waiting ? c.muted : c.text).lineLimit(2)
                    .frame(maxWidth: .infinity, alignment: .leading)
                if !waiting {
                    let saved = p.isSaved(place)
                    Button(action: { p.toggleSaved(place) }) { LfIcon(saved ? "star.fill" : "star", saved ? c.orangeInk : c.icon, 19).frame(width: 36, height: 36).contentShape(Rectangle()) }
                        .buttonStyle(LfPress())
                        .accessibilityLabel(Text(verbatim: tr(saved ? "Remove from saved places" : "Save this place")))
                }
                Button(action: onClose) { LfIcon(LfIcons.close, c.muted, 20).frame(width: 36, height: 36).contentShape(Rectangle()) }
                    .buttonStyle(LfPress())
                    .accessibilityLabel(Text(verbatim: tr("Close")))
            }
            if let add = onAddStop {
                PrimaryButton("Add a stop on the way", icon: "plus", action: add)
            } else {
                HStack(spacing: 10) {
                    PrimaryButton("Navigate", icon: "location.fill") { platform.openUrl("https://maps.apple.com/?daddr=\(at)&dirflg=d") }
                    // Google Maps opens in its app when it is installed, else in the browser.
                    SecondaryButton("Google Maps") { platform.openUrl("https://www.google.com/maps/dir/?api=1&destination=\(at)&travelmode=driving") }
                }
                if let plan = onPlan { SecondaryButton("Plan trip", action: plan) }
            }
        }
    }
}

struct PlanChargerCard: View {
    @EnvironmentObject private var model: AppModel
    @Environment(\.lf) private var c
    let ch: PlanCharger
    let isStop: Bool
    let onAdd: () -> Void
    let onRemove: () -> Void
    let onClose: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(alignment: .top) {
                VStack(alignment: .leading, spacing: 2) {
                    Plain(ch.name).font(.system(size: 16, weight: .semibold)).foregroundColor(c.text).lineLimit(1)
                    Plain(chargerLine(ch, model.prefs)).font(LfType.small).foregroundColor(c.muted).lineLimit(2)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                Button(action: onClose) { LfIcon(LfIcons.close, c.muted, 18).frame(width: 32, height: 32).contentShape(Rectangle()) }
                    .buttonStyle(LfPress())
                    .accessibilityLabel(Text(verbatim: tr("Close")))
            }
            T(isStop ? "Remove this stop" : "Charge here").font(LfType.label).foregroundColor(isStop ? c.text : c.onAccent)
                .frame(maxWidth: .infinity, minHeight: 44)
                .background(Capsule().fill(isStop ? c.raised : c.accent))
                .tap(isStop ? onRemove : onAdd)
        }
        .padding(14)
        .background(RoundedRectangle(cornerRadius: 20, style: .continuous).fill(c.card))
        .overlay(RoundedRectangle(cornerRadius: 20, style: .continuous).strokeBorder(c.line, lineWidth: 1))
        .softShadow(c)
    }
}

/** Up to three routes, each labelled with what it is best at (fastest, shortest, cheapest). */
private struct AltChooser: View {
    @ObservedObject var p: Planner
    @EnvironmentObject private var model: AppModel
    @Environment(\.lf) private var c

    private func stops(_ pl: Plan) -> Int { pl.stops.filter { $0.kwh > 0.01 }.count }

    private func tags(_ i: Int) -> String {
        let alts = p.alts
        let done = alts.indices.filter { alts[$0].plan?.ok == true }
        func plan(_ k: Int) -> Plan { alts[k].plan! }
        let fastest = done.min { plan($0).totalMin < plan($1).totalMin }
        let shortest = done.min { alts[$0].route.totalKm < alts[$1].route.totalKm }
        let cheapest = done.filter { plan($0).cost != nil }.min { (plan($0).cost ?? 0) < (plan($1).cost ?? 0) }
        let fewest = done.map { stops(plan($0)) }.min()
        var out: [String] = []
        if !alts[i].route.ferries.isEmpty { out.append("⛴ " + tr("Ferry")) }
        if done.contains(i) && done.count > 1 && stops(plan(i)) == fewest && done.filter({ stops(plan($0)) == fewest }).count < done.count { out.append(tr("Fewest stops")) }
        if i == fastest { out.append(tr("Fastest")) }
        if i == shortest { out.append(tr("Shortest")) }
        if i == cheapest && done.count > 1 { out.append(tr("Cheapest")) }
        return out.joined(separator: " · ")
    }

    private func info(_ a: Planner.AltRoute) -> String {
        guard let pl = a.plan else { return tr("Working it out…") }
        let n = stops(pl)
        var bits = [planDur(pl.totalMin), tr(n == 1 ? "1 stop" : "\(n) stops"), fmtDistance(a.route.totalKm, model.prefs)]
        if pl.ok { bits.append(tr("arrive \(pl.arrivePct.roundToInt) %")) }
        if let cost = pl.cost { bits.append("≈ " + planMoney(cost, pl.currency)) }
        return bits.joined(separator: " · ")
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            T("Routes").font(LfType.label).foregroundColor(c.text2)
            if p.autoPicked && p.altIndex != 0 {
                T("Switched to the route with the fewest charging stops and the least driving.").font(LfType.tiny).foregroundColor(c.muted).ownHeight()
            }
            ForEach(Array(p.alts.enumerated()), id: \.offset) { i, a in
                let t = tags(i)
                VStack(alignment: .leading, spacing: 1) {
                    Plain(info(a)).font(.system(size: 15, weight: .semibold)).foregroundColor(c.text).lineLimit(1).minimumScaleFactor(0.75)
                    if !t.isEmpty { Plain(t).font(LfType.tiny).foregroundColor(c.muted).lineLimit(1) }
                }
                .padding(.horizontal, 12).padding(.vertical, 10)
                .frame(maxWidth: .infinity, alignment: .leading)
                .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous).strokeBorder(i == p.altIndex ? c.accentInk : c.line2, lineWidth: 1))
                .tap { p.selectRoute(i) }
            }
        }
    }
}

/** The car ferries on the way, with when they leave and how long the wait is. */
private struct FerryRows: View {
    @ObservedObject var p: Planner
    @EnvironmentObject private var platform: Platform
    @Environment(\.lf) private var c
    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            ForEach(Array(p.ferryInfo.enumerated()), id: \.offset) { _, f in
                let at = f.departMs.map { " · " + tr("leaves") + " " + clockOf($0) } ?? ""
                Plain("⛴ \(f.ferry.name) · \(planDur(f.ferry.minutes)) · \(tr("wait")) \(f.waitMin) min\(at)").font(LfType.small).foregroundColor(c.text2).lineLimit(2)
            }
            T("Ferry times: Entur and Transitous where the operator publishes them, otherwise a typical wait is assumed.").font(LfType.tiny).foregroundColor(c.muted).ownHeight()
                .tap { platform.openUrl("https://transitous.org/sources/") }
        }
    }
}

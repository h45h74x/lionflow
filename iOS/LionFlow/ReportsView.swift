import SwiftUI

// The Reports tab: the pages worked out in Core/Reports.swift, drawn like the pages of a report:
// light paper in the light theme, dark paper in the dark theme. Each page lays its charts out in one,
// two or three columns, as many as its width has room for, so it fits a phone, an iPad and anything between.
// The same screen as in the Android app (ui/screens/Reports.kt).

/** A colour that follows the light or dark theme (the app sets the colour scheme from its own theme setting). */
private func paper(_ light: UInt32, _ dark: UInt32) -> Color {
    func ui(_ hex: UInt32) -> UIColor {
        UIColor(red: CGFloat((hex >> 16) & 0xff) / 255, green: CGFloat((hex >> 8) & 0xff) / 255, blue: CGFloat(hex & 0xff) / 255, alpha: CGFloat((hex >> 24) & 0xff) / 255)
    }
    let l = ui(light), d = ui(dark)
    return Color(UIColor { $0.userInterfaceStyle == .dark ? d : l })
}

private enum Paper {
    static let bg = paper(0xFFFAFAF7, 0xFF16191D)
    static let ink = paper(0xFF1B2A3A, 0xFFE9EDF2)
    static let muted = paper(0xFF5F6B7A, 0xFF9AA3AE)
    static let line = paper(0xFFDDE1E6, 0xFF2B3138)
    static let blue = paper(0xFF2A6592, 0xFF6FA8DC)
    static let orange = paper(0xFFC06A2B, 0xFFE59A5C)
    static let green = paper(0xFF1F7A6B, 0xFF4DB6A3)
    static let grey = paper(0xFFE9ECEF, 0xFF242A31)
    static let series = [blue, orange, green]
}

/** A rough height of a block, to share the blocks out evenly between columns. */
private func weightOf(_ b: Reports.Block) -> Int {
    switch b {
    case .bars(_, _, let legend, let rows, _): return 40 + (legend.count > 1 ? 20 : 0) + rows.reduce(0) { $0 + 10 + 16 * $1.values.count }
    case .mix: return 70
    case .facts(_, let rows): return 30 + 22 * rows.count
    case .grid(_, _, _, let rows): return 60 + 44 * rows.count
    case .callout: return 50
    }
}

/** The blocks shared out between n columns, in reading order: each column takes the next blocks until it has its share. */
private func columns(_ blocks: [Reports.Block], _ n: Int) -> [[Reports.Block]] {
    if n <= 1 || blocks.count <= 1 { return [blocks] }
    let total = Double(blocks.reduce(0) { $0 + weightOf($1) })
    var out = Array(repeating: [Reports.Block](), count: n)
    var col = 0
    var acc = 0.0
    for (i, b) in blocks.enumerated() {
        let left = blocks.count - i
        if col < n - 1 && !out[col].isEmpty && (acc + Double(weightOf(b)) / 2 > total * Double(col + 1) / Double(n) || left < n - col) { col += 1 }
        out[col].append(b)
        acc += Double(weightOf(b))
    }
    return out.filter { !$0.isEmpty }
}

/** Text that is already in the user's language. */
private func P(_ text: String, _ size: CGFloat, _ color: Color = Paper.ink, _ weight: Font.Weight = .regular) -> Text {
    Plain(text).font(.system(size: size, weight: weight)).foregroundColor(color)
}

struct ReportsView: View {
    @EnvironmentObject private var model: AppModel
    @Environment(\.lf) private var c
    let wide: Bool
    // The span the reports cover, picked at the top.
    @State private var period = ReportPeriod.all
    @State private var from = Date().addingTimeInterval(-30 * 86_400)
    @State private var to = Date()

    private func report() -> Reports.Report {
        let ui = model.ui
        let span = ReportPeriod.range(period, now: nowMillis(), from: Int64(from.timeIntervalSince1970 * 1000), to: Int64(to.timeIntervalSince1970 * 1000))
        let trips = ui.trips.filter { ReportPeriod.contains(span, $0.startMillis) }
        let s = model.prefs
        let st = ui.status
        let noKwh = !ui.trips.contains { ($0.kwh ?? 0.0) > 0 }
        let fuel = st?.energyType == "Fuel" || st?.isMildHybrid == true || (Caps.fuel(st) && noKwh && ui.trips.contains { ($0.liters ?? 0.0) > 0 })
        let sessions = ChargeLog.sessions.filter { ReportPeriod.contains(span, $0.start) }
        let places = ChargeLog.places
        let charges = sessions.map { x -> Reports.Charge in
            let m = ChargeLog.match(x, places)
            return Reports.Charge(start: x.start, end: x.end, startPct: x.startPct, endPct: x.endPct, kwh: x.kwh, peakKw: x.peakKw, dc: x.mode == "Quick",
                                  kind: m.kind, place: m.label, price: m.price)
        }
        let newKwh: Double? = s.batteryKwh > 0 ? s.batteryKwh : st?.capacityKwh
        var tempNote = ""
        switch model.reportTempsState {
        case "loading": tempNote = tr("Getting the temperature history…")
        case "nopos": tempNote = tr("The temperature history needs the car's position, which isn't known yet.")
        case "failed": tempNote = tr("Couldn't get the temperature history. It is tried again the next time you open Reports.")
        default: break
        }
        let temps = model.reportTemps
        var battery: Double? = nil
        if let st = st, Caps.battery(st), !fuel { battery = ChargePower.usableKwh(st) }
        return Reports.build(
            Reports.Input(trips: trips, charges: charges, tempAt: { temps[$0 / 3_600_000] }, carName: s.carName, batteryKwh: battery, fuel: fuel,
                          currency: places.currency, health: st?.residualKwh != nil ? ChargeSession.healthEstimate(ChargeLog.healthSessions(newKwh), newKwh)?.0 : nil, tempNote: tempNote),
            Reports.Units(miles: s.distanceUnit == "mi", fahrenheit: s.tempUnit == "f", locale: L10n.locale, fuelEconomyUnit: s.fuelEconomyUnit, tr: { tr($0) }))
    }

    /** Everything there is: what the server still has (it keeps about two months; half a year is asked for to be sure), and the history kept on this phone. */
    private func load() {
        if !model.ui.tripsLoading { model.ensureTrips(180) }
        if let oldest = model.ui.trips.compactMap({ $0.startMillis }).min() { model.loadReportTemps(oldest) }
    }

    /// The span of time: a row of choices, and the two dates when the user picks them.
    @ViewBuilder private var periodPicker: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                ForEach(ReportPeriod.choices, id: \.0) { key, label in
                    let on = key == period
                    T(label).font(LfType.label).foregroundColor(on ? c.onAccent : c.text)
                        .padding(.horizontal, 14).padding(.vertical, 8)
                        .background(Capsule().fill(on ? c.accent : c.raised))
                        .onTapGesture { period = key }
                }
            }
        }
        if period == ReportPeriod.custom {
            HStack(spacing: 10) {
                DatePicker(selection: $from, displayedComponents: [.date]) { T("From").foregroundColor(c.muted) }
                DatePicker(selection: $to, displayedComponents: [.date]) { T("To").foregroundColor(c.muted) }
            }
            if to < from { T("The end is before the start.").font(LfType.small).foregroundColor(c.orangeInk) }
        }
    }

    var body: some View {
        let ui = model.ui
        let r = report()
        ScreenColumn(wide: wide, maxWidth: 1400, refreshing: model.ui.refreshing, onRefresh: { model.refreshNow() }) {
            if !wide { BackLink(label: "Home") { model.setTab(.home) } }
            ScreenHeader(kicker: "All your history", title: "Reports") { EmptyView() }
            periodPicker
            if ui.tripsLoading {
                HStack(spacing: 10) { Busy(); T("Loading trips…").font(LfType.small).foregroundColor(c.muted) }
            }
            if r.pages.isEmpty && !ui.tripsLoading {
                T("No trips or charging sessions yet. The reports fill in as you drive.").font(LfType.small).foregroundColor(c.muted).ownHeight()
            }
            // The server only keeps about two months: offer to build a longer history on this phone.
            if !model.prefs.keepTrips && !model.isDemo {
                LfCard {
                    VStack(alignment: .leading, spacing: 8) {
                        T("Build a longer history").font(LfType.label).foregroundColor(c.text)
                        T("Peugeot keeps only about the last 2 months of trips. LionFlow can save every trip it downloads on this phone, so the reports grow month by month from now on.")
                            .font(LfType.small).foregroundColor(c.muted).ownHeight()
                        SecondaryButton("Keep trip history on this phone") {
                            model.update { $0.keepTrips = true }
                            model.loadTrips()
                        }
                    }
                }
            }
            let total = r.pages.count
            ForEach(Array(r.pages.enumerated()), id: \.offset) { i, page in ReportPage(report: r, page: page, n: i + 1, total: total) }
        }
        .onAppear(perform: load)
        .onChange(of: ui.tripsLoading) { _ in load() }
        .onChange(of: ui.status?.lat) { _ in load() }
    }
}

private struct Rule: View {
    var body: some View { Rectangle().fill(Paper.line).frame(height: 1) }
}

private struct ReportPage: View {
    let report: Reports.Report
    let page: Reports.Page
    let n: Int
    let total: Int
    @State private var width: CGFloat = 0

    var body: some View {
        let pad: CGFloat = width < 400 ? 14 : (width < 900 ? 20 : 28)
        let inner = width - pad * 2
        // Room for charts about 300 points wide or more: one column on a phone, two on an iPad, three on a big screen.
        let nCols = inner >= 1000 ? 3 : (inner >= 600 ? 2 : 1)
        let cols = columns(page.blocks, nCols)
        VStack(alignment: .leading, spacing: 14) {
            HStack(spacing: 8) {
                Rectangle().fill(Paper.blue).frame(width: 4, height: 14)
                P(report.head, 12, Paper.blue, .bold).lineLimit(1).frame(maxWidth: .infinity, alignment: .leading)
                P(String(format: "%02d / %02d", n, total), 12, Paper.muted, .semibold)
            }
            VStack(alignment: .leading, spacing: 2) {
                P(page.title, nCols > 1 ? 28 : 24, Paper.ink, .bold).fixedSize(horizontal: false, vertical: true)
                P(page.subtitle, 13, Paper.muted).fixedSize(horizontal: false, vertical: true)
            }
            if !page.stats.isEmpty {
                Rule()
                HStack(alignment: .top, spacing: 8) {
                    ForEach(Array(page.stats.enumerated()), id: \.offset) { _, stat in
                        VStack(alignment: .leading, spacing: 0) {
                            P(stat.value, nCols > 1 ? 28 : 22, Paper.ink, .bold).lineLimit(1).minimumScaleFactor(0.6)
                            P(stat.label, 11, Paper.muted).lineLimit(2).fixedSize(horizontal: false, vertical: true)
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                    }
                }
            }
            if !page.blocks.isEmpty {
                Rule()
                HStack(alignment: .top, spacing: 28) {
                    ForEach(Array(cols.enumerated()), id: \.offset) { _, list in
                        VStack(alignment: .leading, spacing: 14) {
                            ForEach(Array(list.enumerated()), id: \.offset) { k, block in
                                if k > 0 { Rule() }
                                BlockView(block: block)
                            }
                        }
                        .frame(maxWidth: .infinity, alignment: .topLeading)
                    }
                    ForEach(0..<max(0, nCols - cols.count), id: \.self) { _ in Color.clear.frame(maxWidth: .infinity, maxHeight: 1) }
                }
            }
            if !page.notes.isEmpty {
                Rule()
                ForEach(page.notes, id: \.self) { P($0, 11, Paper.muted).fixedSize(horizontal: false, vertical: true) }
            }
            P(report.foot.uppercased(with: L10n.locale), 10, Paper.blue, .semibold).fixedSize(horizontal: false, vertical: true)
        }
        .padding(.horizontal, pad)
        .padding(.vertical, pad + 2)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(RoundedRectangle(cornerRadius: 8, style: .continuous).fill(Paper.bg))
        .overlay(RoundedRectangle(cornerRadius: 8, style: .continuous).strokeBorder(Paper.line, lineWidth: 1))
        .background(GeometryReader { g in
            Color.clear
                .onAppear { width = g.size.width }
                .onChange(of: g.size.width) { width = $0 }
        })
    }
}

private struct BlockTitle: View {
    let title: String
    let note: String
    var body: some View {
        HStack(alignment: .lastTextBaseline, spacing: 8) {
            P(title, 15, Paper.ink, .semibold)
            if !note.isEmpty { P(note, 11, Paper.muted).lineLimit(1) }
        }
    }
}

private struct BlockView: View {
    let block: Reports.Block

    var body: some View {
        switch block {
        case .bars(let title, let note, let legend, let rows, let color): bars(title, note, legend, rows, color)
        case .mix(let title, let parts): mix(title, parts)
        case .facts(let title, let rows): facts(title, rows)
        case .grid(let title, let note, let cols, let rows): grid(title, note, cols, rows)
        case .callout(let big, let text):
            HStack(spacing: 14) {
                P(big, 30, Paper.blue, .bold).fixedSize()
                P(text, 14).fixedSize(horizontal: false, vertical: true)
            }
        }
    }

    private func bars(_ title: String, _ note: String, _ legend: [String], _ rows: [Reports.Bar], _ color: Int) -> some View {
        let top = rows.flatMap { $0.values }.compactMap { $0 }.max() ?? 0
        let maxV = top > 0 ? top : 1.0
        let sideChars = rows.map { $0.side.count }.max() ?? 0
        let textChars = rows.map { $0.texts.map { $0.count }.max() ?? 0 }.max() ?? 0
        return VStack(alignment: .leading, spacing: 8) {
            BlockTitle(title: title, note: note)
            if legend.count > 1 {
                HStack(spacing: 16) {
                    ForEach(Array(legend.enumerated()), id: \.offset) { i, name in
                        HStack(spacing: 6) { Rectangle().fill(Paper.series[i % 3]).frame(width: 10, height: 10); P(name, 12, Paper.muted) }
                    }
                }
            }
            ForEach(Array(rows.enumerated()), id: \.offset) { _, row in
                HStack(alignment: .center, spacing: 0) {
                    VStack(alignment: .leading, spacing: 0) {
                        P(row.label, 13, Paper.ink, .semibold).lineLimit(1).minimumScaleFactor(0.75)
                        if !row.sub.isEmpty { P(row.sub, 10, Paper.muted).lineLimit(1) }
                    }
                    .frame(width: 92, alignment: .leading)
                    VStack(alignment: .leading, spacing: 3) {
                        ForEach(Array(row.values.enumerated()), id: \.offset) { i, v in
                            GeometryReader { g in
                                // The longest bar leaves room for the longest figure after it.
                                let scale = min(max((g.size.width - CGFloat(textChars) * 7 - 10) / max(g.size.width, 1), 0.25), 0.85)
                                let w = g.size.width * CGFloat(min(max((v ?? 0) / maxV, 0), 1)) * scale
                                HStack(spacing: 6) {
                                    if w > 1 { Rectangle().fill(row.values.count > 1 ? Paper.series[i % 3] : Paper.series[color % 3]).frame(width: w, height: 13) }
                                    P(i < row.texts.count ? row.texts[i] : "", 12, Paper.ink, .semibold).lineLimit(1).fixedSize()
                                }
                                .frame(height: 16)
                            }
                            .frame(height: 16)
                        }
                    }
                    .frame(maxWidth: .infinity)
                    if sideChars > 0 { P(row.side, 10, Paper.muted).lineLimit(1).frame(width: CGFloat(sideChars * 6 + 10), alignment: .trailing) }
                }
            }
        }
    }

    private func mix(_ title: String, _ parts: [Reports.Part]) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            BlockTitle(title: title, note: "")
            GeometryReader { g in
                HStack(spacing: 0) {
                    ForEach(Array(parts.enumerated()), id: \.offset) { i, p in
                        Rectangle().fill(Paper.series[i % 3]).frame(width: g.size.width * CGFloat(p.share), height: 18)
                    }
                }
            }
            .frame(height: 18)
            // The names stand under the bar: a small part has no room for its own name.
            HStack(spacing: 16) {
                ForEach(Array(parts.enumerated()), id: \.offset) { i, p in
                    HStack(spacing: 6) {
                        Rectangle().fill(Paper.series[i % 3]).frame(width: 10, height: 10)
                        P("\(p.label) \((p.share * 100).roundToLong) %", 13, Paper.ink, .semibold)
                    }
                }
            }
        }
    }

    private func facts(_ title: String, _ rows: [Reports.Fact]) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            BlockTitle(title: title, note: "")
            ForEach(Array(rows.enumerated()), id: \.offset) { _, row in
                HStack(alignment: .top, spacing: 10) {
                    P(row.label, 13, Paper.muted).fixedSize(horizontal: false, vertical: true).frame(maxWidth: .infinity, alignment: .leading)
                    P(row.value, 13, Paper.ink, .semibold).multilineTextAlignment(.trailing).fixedSize(horizontal: false, vertical: true).frame(maxWidth: .infinity, alignment: .trailing)
                }
            }
        }
    }

    private func grid(_ title: String, _ note: String, _ cols: [String], _ rows: [Reports.GridRow]) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            BlockTitle(title: title, note: note)
            HStack(spacing: 3) {
                Color.clear.frame(width: 62, height: 1)
                ForEach(Array(cols.enumerated()), id: \.offset) { _, col in P(col, 11, Paper.ink, .semibold).lineLimit(1).frame(maxWidth: .infinity) }
            }
            .padding(.top, 4)
            ForEach(Array(rows.enumerated()), id: \.offset) { _, row in
                HStack(spacing: 3) {
                    P(row.label, 12, Paper.ink, .semibold).lineLimit(1).minimumScaleFactor(0.75).frame(width: 62, alignment: .leading)
                    ForEach(Array(row.cells.enumerated()), id: \.offset) { _, cell in
                        VStack(spacing: 0) {
                            P(cell?.value ?? "—", 15, cell?.weak == true ? Paper.muted : Paper.ink, .bold).lineLimit(1)
                            P(cell?.sub ?? " ", 10, Paper.muted).lineLimit(1).minimumScaleFactor(0.7)
                        }
                        .padding(.vertical, 6)
                        .frame(maxWidth: .infinity)
                        .background(cellColor(cell))
                    }
                }
            }
        }
    }

    /** Over the average: orange. Under: green. Little driving: grey. */
    private func cellColor(_ cell: Reports.Cell?) -> Color {
        guard let cell = cell, !cell.weak else { return Paper.grey }
        return cell.heat >= 0 ? Paper.orange.opacity(0.12 + 0.5 * cell.heat) : Paper.green.opacity(0.12 - 0.4 * cell.heat)
    }
}

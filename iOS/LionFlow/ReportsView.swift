import SwiftUI

// The Reports tab: the pages worked out in Core/Reports.swift, drawn like the pages of a printed report
// (light paper and the same colours in the light and the dark theme). The same screen as in the Android app
// (ui/screens/Reports.kt).

private enum Paper {
    static let bg = Color(hex: 0xFFFAFAF7)
    static let ink = Color(hex: 0xFF1B2A3A)
    static let muted = Color(hex: 0xFF5F6B7A)
    static let line = Color(hex: 0xFFDDE1E6)
    static let blue = Color(hex: 0xFF2A6592)
    static let orange = Color(hex: 0xFFC06A2B)
    static let green = Color(hex: 0xFF1F7A6B)
    static let grey = Color(hex: 0xFFE9ECEF)
    static let series = [blue, orange, green]
}

/** Text that is already in the user's language. */
private func P(_ text: String, _ size: CGFloat, _ color: Color = Paper.ink, _ weight: Font.Weight = .regular) -> Text {
    Plain(text).font(.system(size: size, weight: weight)).foregroundColor(color)
}

struct ReportsView: View {
    @EnvironmentObject private var model: AppModel
    @Environment(\.lf) private var c
    let wide: Bool

    private func report() -> Reports.Report {
        let ui = model.ui
        let s = model.prefs
        let st = ui.status
        let noKwh = !ui.trips.contains { ($0.kwh ?? 0.0) > 0 }
        let fuel = st?.energyType == "Fuel" || st?.isMildHybrid == true || (Caps.fuel(st) && noKwh && ui.trips.contains { ($0.liters ?? 0.0) > 0 })
        let places = ChargeLog.places
        let sessions = ChargeLog.sessions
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
            Reports.Input(trips: ui.trips, charges: charges, tempAt: { temps[$0 / 3_600_000] }, carName: s.carName, batteryKwh: battery, fuel: fuel,
                          currency: places.currency, health: st?.residualKwh != nil ? ChargeSession.healthEstimate(sessions, newKwh)?.0 : nil, tempNote: tempNote),
            Reports.Units(miles: s.distanceUnit == "mi", fahrenheit: s.tempUnit == "f", locale: L10n.locale, tr: { tr($0) }))
    }

    /** Everything there is: what the server still has (it keeps about two months; half a year is asked for to be sure), and the history kept on this phone. */
    private func load() {
        if !model.ui.tripsLoading { model.ensureTrips(180) }
        if let oldest = model.ui.trips.compactMap({ $0.startMillis }).min() { model.loadReportTemps(oldest) }
    }

    var body: some View {
        let ui = model.ui
        let r = report()
        ScreenColumn(wide: wide, maxWidth: 1180) {
            if !wide { BackLink(label: "Home") { model.setTab(.home) } }
            ScreenHeader(kicker: "All your history", title: "Reports") { EmptyView() }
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
            if wide {
                // Two pages side by side, like an open report.
                ForEach(Array(stride(from: 0, to: total, by: 2)), id: \.self) { i in
                    HStack(alignment: .top, spacing: 14) {
                        ReportPage(report: r, page: r.pages[i], n: i + 1, total: total)
                        if i + 1 < total { ReportPage(report: r, page: r.pages[i + 1], n: i + 2, total: total) } else { Color.clear.frame(maxWidth: .infinity, maxHeight: 1) }
                    }
                }
            } else {
                ForEach(Array(r.pages.enumerated()), id: \.offset) { i, page in ReportPage(report: r, page: page, n: i + 1, total: total) }
            }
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

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            HStack(spacing: 8) {
                Rectangle().fill(Paper.blue).frame(width: 4, height: 14)
                P(report.head, 12, Paper.blue, .bold).lineLimit(1).frame(maxWidth: .infinity, alignment: .leading)
                P(String(format: "%02d / %02d", n, total), 12, Paper.muted, .semibold)
            }
            VStack(alignment: .leading, spacing: 2) {
                P(page.title, 24, Paper.ink, .bold).fixedSize(horizontal: false, vertical: true)
                P(page.subtitle, 13, Paper.muted).fixedSize(horizontal: false, vertical: true)
            }
            if !page.stats.isEmpty {
                Rule()
                HStack(alignment: .top, spacing: 8) {
                    ForEach(Array(page.stats.enumerated()), id: \.offset) { _, stat in
                        VStack(alignment: .leading, spacing: 0) {
                            P(stat.value, 22, Paper.ink, .bold).lineLimit(1).minimumScaleFactor(0.6)
                            P(stat.label, 11, Paper.muted).lineLimit(2).fixedSize(horizontal: false, vertical: true)
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                    }
                }
            }
            ForEach(Array(page.blocks.enumerated()), id: \.offset) { _, block in
                Rule()
                BlockView(block: block)
            }
            if !page.notes.isEmpty {
                Rule()
                ForEach(page.notes, id: \.self) { P($0, 11, Paper.muted).fixedSize(horizontal: false, vertical: true) }
            }
            P(report.foot.uppercased(with: L10n.locale), 10, Paper.blue, .semibold).fixedSize(horizontal: false, vertical: true)
        }
        .padding(.horizontal, 18)
        .padding(.vertical, 20)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(RoundedRectangle(cornerRadius: 6, style: .continuous).fill(Paper.bg))
        .overlay(RoundedRectangle(cornerRadius: 6, style: .continuous).strokeBorder(Paper.line, lineWidth: 1))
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

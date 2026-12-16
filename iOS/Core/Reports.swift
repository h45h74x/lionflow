import Foundation

/// The Reports tab: everything LionFlow has about the car's trips and charging, worked out into pages of figures,
/// bars and tables (laid out like a printed report). This file only does the sums and the wording; the screens draw
/// the pages. A port of the Android app's model/Reports.kt, function by function.
enum Reports {
    /** How to word and format things: the user's units and language. */
    struct Units {
        var miles: Bool
        var fahrenheit: Bool
        var locale = Locale(identifier: "en_US")
        var zone = TimeZone.current
        var fuelEconomyUnit = "l100"
        var tr: (String) -> String = { $0 }
    }

    struct Stat: Equatable { var value: String; var label: String }

    /** One row of a bar chart: one bar per series (`values` and `texts` go together; a nil value draws no bar). */
    struct Bar: Equatable {
        var label: String
        var sub: String
        var values: [Double?]
        var texts: [String]
        var side = ""
    }

    /** `heat`: -1 (well under the average, good) to 1 (well over). `weak`: too little driving to say much. */
    struct Cell: Equatable { var value: String; var sub: String; var heat: Double; var weak: Bool }
    struct Fact: Equatable { var label: String; var value: String }
    struct Part: Equatable { var label: String; var share: Double }
    struct GridRow: Equatable { var label: String; var cells: [Cell?] }

    enum Block: Equatable {
        /** `color`: which of the report's colours a one-series chart uses (0 blue, 1 orange, 2 green). */
        case bars(title: String, note: String, legend: [String], rows: [Bar], color: Int)
        /** Shares of a whole, drawn as one split bar. */
        case mix(title: String, parts: [Part])
        case facts(title: String, rows: [Fact])
        case grid(title: String, note: String, cols: [String], rows: [GridRow])
        case callout(big: String, text: String)
    }

    struct Page: Equatable { var title: String; var subtitle: String; var stats: [Stat]; var blocks: [Block]; var notes: [String] }
    struct Report: Equatable { var head: String; var foot: String; var pages: [Page] }

    /** A charging session with where it happened: `kind` home | known | public, `price` per kWh when known. */
    struct Charge {
        var start: Int64
        var end: Int64
        var startPct: Double
        var endPct: Double
        var kwh: Double
        var peakKw: Double?
        var dc: Bool
        var kind: String
        var place: String
        var price: Double?
    }

    struct Input {
        var trips: [Trip]
        var charges: [Charge]
        /** The outside temperature (°C) at a time, or nil when it isn't known. */
        var tempAt: (Int64) -> Double?
        var carName: String
        var batteryKwh: Double?
        /** A car that burns fuel: the figures are litres, and there is no charging page. */
        var fuel: Bool
        var currency: String
        /** Battery health in % (LionFlow's estimate), when there is one. */
        var health: Double? = nil
        /** Why there are no temperatures (shown on the temperature page), or empty. */
        var tempNote = ""
    }

    private static let mi = 0.621371

    private static func f1(_ v: Double) -> String { Fmt.fixed(v, 1) }
    private static func n0(_ v: Double) -> String { Fmt.grouped(v.roundToLong) }

    private struct Ctx {
        let u: Units
        let fuel: Bool
        var cal: Calendar

        init(_ u: Units, _ fuel: Bool) {
            self.u = u
            self.fuel = fuel
            var c = Calendar(identifier: .gregorian)
            c.timeZone = u.zone
            cal = c
        }

        func tr(_ s: String, _ a: String...) -> String {
            var t = u.tr(s)
            for (i, v) in a.enumerated() { t = t.replacingOccurrences(of: "{\(i)}", with: v) }
            return t
        }
        var per100: String { fuel ? FuelEconomy.unit(u.fuelEconomyUnit) : "kWh/100 km" }
        func shown(_ v: Double) -> Double? { fuel ? FuelEconomy.value(v, u.fuelEconomyUnit) : v }
        func consumption(_ v: Double) -> String { fuel ? FuelEconomy.number(v, u.fuelEconomyUnit) : Reports.f1(v) }
        var unit: String { fuel ? "l" : "kWh" }
        func dist(_ km: Double) -> String { u.miles ? n0(km * mi) + " mi" : n0(km) + " km" }
        func speed(_ kmh: Double) -> String { u.miles ? "\((kmh * mi).roundToLong) mph" : "\(kmh.roundToLong) km/h" }
        func temp(_ c: Double) -> String { u.fahrenheit ? "\((c * 9 / 5 + 32).roundToLong)°F" : "\(c.roundToLong)°C" }
        func dur(_ min: Double) -> String {
            let m = min.roundToLong
            return m >= 60 ? "\(m / 60) h \(m % 60) min" : "\(m) min"
        }
        func energy(_ t: Trip) -> Double? {
            guard let e = fuel ? t.liters : t.kwh, e > 0 else { return nil }
            return e
        }
        /** Trips whose energy figure can be trusted for an average. */
        func usable(_ t: Trip) -> Bool {
            guard let e = energy(t), t.distanceKm >= 1.0 else { return false }
            let p = e / t.distanceKm * 100
            return fuel ? (p >= 1.0 && p <= 40.0) : (p >= 5.0 && p <= 80.0)
        }
        func avg(_ list: [Trip]) -> Double? {
            let ok = list.filter { usable($0) }
            let km = ok.reduce(0.0) { $0 + $1.distanceKm }
            return km > 0 ? ok.reduce(0.0) { $0 + (energy($1) ?? 0.0) } / km * 100 : nil
        }
        private func fmt(_ pattern: String, _ ms: Int64) -> String {
            let f = DateFormatter()
            f.locale = u.locale
            f.timeZone = u.zone
            f.dateFormat = pattern
            return f.string(from: Date(timeIntervalSince1970: Double(ms) / 1000))
        }
        func day(_ ms: Int64) -> String { fmt("d MMM yyyy", ms) }
        func month(_ ms: Int64) -> String { fmt("MMM yyyy", ms) }
        private func parts(_ ms: Int64) -> DateComponents {
            cal.dateComponents([.year, .month, .day, .weekday, .hour], from: Date(timeIntervalSince1970: Double(ms) / 1000))
        }
        func monthKey(_ ms: Int64) -> Int { let p = parts(ms); return (p.year ?? 0) * 12 + (p.month ?? 1) - 1 }
        func dayKey(_ ms: Int64) -> Int { let p = parts(ms); return (p.year ?? 0) * 400 + (p.month ?? 1) * 32 + (p.day ?? 1) }
        /** 0 = Monday … 6 = Sunday. */
        func weekday(_ ms: Int64) -> Int { ((parts(ms).weekday ?? 1) + 5) % 7 }
        func hour(_ ms: Int64) -> Int { parts(ms).hour ?? 0 }
        /** "0–5°C" from Celsius edges; open at either end with nil. */
        func tempRange(_ lo: Double?, _ hi: Double?) -> String {
            func n(_ c: Double) -> String { u.fahrenheit ? "\((c * 9 / 5 + 32).roundToLong)" : "\(c.roundToLong)" }
            let d = u.fahrenheit ? "°F" : "°C"
            if let lo = lo, let hi = hi { return "\(n(lo))–\(n(hi))\(d)" }
            if let hi = hi { return "< \(n(hi))\(d)" }
            return "\(n(lo ?? 0))\(d)+"
        }
    }

    /** Edges in km/h or km that read as round numbers in the user's unit. */
    private static func speedEdges(_ miles: Bool) -> [Int] { miles ? [25, 45, 60] : [40, 70, 100] }
    private static func lengthEdges(_ miles: Bool) -> [Int] { miles ? [3, 6, 12, 30, 60] : [5, 10, 20, 50, 100] }
    private static func bin(_ v: Double, _ edges: [Double]) -> Int {
        var i = 0
        while i < edges.count && v >= edges[i] { i += 1 }
        return i
    }
    private static func rangeLabels(_ edges: [Int], _ unit: String) -> [String] {
        (0...edges.count).map { i in i == 0 ? "0–\(edges[0]) \(unit)" : i == edges.count ? "\(edges[i - 1])+ \(unit)" : "\(edges[i - 1])–\(edges[i]) \(unit)" }
    }
    private static func at(_ a: [Double], _ i: Int) -> Double? { a.indices.contains(i) ? a[i] : nil }
    private static func km(_ list: [Trip]) -> Double { list.reduce(0.0) { $0 + $1.distanceKm } }
    /** Groups in the order of their keys. */
    private static func grouped<T>(_ items: [T], _ key: (T) -> Int) -> [(key: Int, items: [T])] {
        var map: [Int: [T]] = [:]
        for it in items { map[key(it), default: []].append(it) }
        return map.keys.sorted().map { ($0, map[$0] ?? []) }
    }
    /** The first of the largest (like Kotlin's maxByOrNull) and of the smallest. */
    private static func maxBy<T>(_ items: [T], _ f: (T) -> Double) -> T? {
        var best: T? = nil
        var top = 0.0
        for it in items { let v = f(it); if best == nil || v > top { best = it; top = v } }
        return best
    }
    private static func minBy<T>(_ items: [T], _ f: (T) -> Double) -> T? { maxBy(items) { -f($0) } }

    private static let tempEdges: [Double] = [-10, -5, 0, 5, 10, 15, 20, 25]
    private static let tempRows: [Double] = [0, 10, 20]

    static func build(_ input: Input, _ u: Units) -> Report {
        let x = Ctx(u, input.fuel)
        let trips = stableSorted(input.trips.filter { $0.startMillis != nil && $0.distanceKm >= 0.3 }) { ($0.startMillis ?? 0) < ($1.startMillis ?? 0) }
        var battery = ""
        if let b = input.batteryKwh, !input.fuel { battery = " / \(b.roundToLong) kWh" }
        let head = input.carName.uppercased(with: u.locale) + battery
        if trips.isEmpty && input.charges.isEmpty { return Report(head: head, foot: "", pages: []) }
        let times = trips.compactMap { $0.startMillis } + input.charges.map { $0.start }
        let foot = x.day(times.min() ?? 0) + " – " + x.day(times.max() ?? 0) + " · " + x.tr("{0} trips", "\(trips.count)") + " · LionFlow"
        var pages: [Page] = []
        if !trips.isEmpty {
            pages.append(overview(x, trips, input))
            pages.append(temperature(x, trips, input))
            pages.append(speed(x, trips, input))
            pages.append(lengths(x, trips))
        }
        if !input.charges.isEmpty && !input.fuel { pages.append(charging(x, trips, input)) }
        return Report(head: head, foot: foot, pages: pages)
    }

    // ---------------- 1: overview ----------------

    private static func overview(_ x: Ctx, _ trips: [Trip], _ input: Input) -> Page {
        let total = km(trips)
        let avg = x.avg(trips)
        let first = trips.first?.startMillis ?? 0
        let last = trips.last?.startMillis ?? 0
        let sec = trips.reduce(0.0) { $0 + ($1.durationSec ?? 0.0) }
        let timedKm = km(trips.filter { ($0.durationSec ?? 0.0) > 0 })
        let energy = trips.reduce(0.0) { $0 + (x.energy($1) ?? 0.0) }
        let days = Set(trips.map { x.dayKey($0.startMillis ?? 0) }).count
        let span = Int((last - first) / 86_400_000) + 1
        var facts: [Fact] = []
        if sec > 0 { facts.append(Fact(label: x.tr("Time driving"), value: x.dur(sec / 60))) }
        if energy > 0 { facts.append(Fact(label: x.tr(x.fuel ? "Fuel used" : "Energy used"), value: "\(n0(energy)) \(x.unit)")) }
        if sec > 0 && timedKm > 0 { facts.append(Fact(label: x.tr("Average speed"), value: x.speed(timedKm / (sec / 3600)))) }
        facts.append(Fact(label: x.tr("Average trip"), value: x.dist(total / Double(trips.count)) + (sec > 0 ? " · " + x.dur(sec / 60 / Double(trips.count)) : "")))
        facts.append(Fact(label: x.tr("Days with driving"), value: x.tr("{0} of {1}", "\(days)", "\(span)")))
        facts.append(Fact(label: x.tr("Average per driving day"), value: x.dist(total / Double(days)) + " · " + x.tr("{0} trips", f1(Double(trips.count) / Double(days)))))

        // Month by month (the last 24 with driving).
        let byMonth = Array(grouped(trips) { x.monthKey($0.startMillis ?? 0) }.suffix(24))
        let monthKm = byMonth.map { m -> Bar in
            let d = km(m.items)
            return Bar(label: x.month(m.items[0].startMillis ?? 0), sub: x.tr("{0} trips", "\(m.items.count)"), values: [d], texts: [x.dist(d)])
        }
        let monthAvg = byMonth.compactMap { m -> Bar? in
            guard let a = x.avg(m.items) else { return nil }
            return Bar(label: x.month(m.items[0].startMillis ?? 0), sub: x.dist(km(m.items.filter { x.usable($0) })), values: [x.shown(a)], texts: [x.consumption(a)])
        }

        // Weekdays, Monday first.
        let names = DateFormatter()
        names.locale = x.u.locale
        names.timeZone = TimeZone(identifier: "UTC")
        names.dateFormat = "EEEE"
        var byDay: [Int: [Trip]] = [:]
        for t in trips { byDay[x.weekday(t.startMillis ?? 0), default: []].append(t) }
        let weekdays = (0...6).map { d -> Bar in
            let list = byDay[d] ?? []
            let dk = km(list)
            // 5 January 1970 was a Monday.
            let raw = names.string(from: Date(timeIntervalSince1970: Double(4 + d) * 86_400 + 43_200))
            let name = raw.prefix(1).uppercased(with: x.u.locale) + raw.dropFirst()
            return Bar(label: name, sub: x.tr("{0} trips", "\(list.count)"), values: [dk], texts: [x.dist(dk) + " · \((dk / total * 100).roundToLong) %"])
        }

        // When the trips start.
        let hours = [0, 6, 9, 12, 15, 18, 21, 24]
        var byHour: [Int: Int] = [:]
        for t in trips {
            let h = x.hour(t.startMillis ?? 0)
            let i = (0..<(hours.count - 1)).first { h < hours[$0 + 1] } ?? 0
            byHour[i, default: 0] += 1
        }
        let clock = (0..<(hours.count - 1)).map { i -> Bar in
            let n = byHour[i] ?? 0
            return Bar(label: String(format: "%02d–%02d", hours[i], hours[i + 1]), sub: "", values: [Double(n)], texts: [x.tr("{0} trips", "\(n)")])
        }

        var blocks: [Block] = [.facts(title: x.tr("Totals"), rows: facts), .bars(title: x.tr("Distance per month"), note: "", legend: [], rows: monthKm, color: 0)]
        if !monthAvg.isEmpty { blocks.append(.bars(title: x.tr("Consumption per month"), note: x.per100, legend: [], rows: monthAvg, color: 1)) }
        blocks.append(.bars(title: x.tr("Distance by weekday"), note: "", legend: [], rows: weekdays, color: 2))
        blocks.append(.bars(title: x.tr("When trips start"), note: "", legend: [], rows: clock, color: 0))
        var notes: [String] = []
        let estimated = trips.filter { $0.energyEstimated }.count
        if estimated > 0 { notes.append(x.tr("The car reported no energy for {0} trips; LionFlow worked it out from the battery level.", "\(estimated)")) }
        return Page(
            title: x.tr("Driving overview"), subtitle: x.tr("Everything LionFlow has about your trips, {0} – {1}", x.day(first), x.day(last)),
            stats: [Stat(value: x.dist(total), label: x.tr("Total distance")), Stat(value: avg.map { x.consumption($0) } ?? "—", label: x.per100), Stat(value: n0(Double(trips.count)), label: x.tr("Trips"))],
            blocks: blocks, notes: notes)
    }

    // ---------------- 2: temperature ----------------

    private static func temperature(_ x: Ctx, _ trips: [Trip], _ input: Input) -> Page {
        let title = x.tr("Consumption & temperature")
        let sub = x.tr("How the outside temperature changes what the car uses")
        let withTemp: [(Trip, Double)] = trips.filter { x.usable($0) }.compactMap { t in input.tempAt(t.startMillis ?? 0).map { (t, $0) } }
        if withTemp.count < 5 {
            return Page(title: title, subtitle: sub, stats: [], blocks: [], notes: [input.tempNote.isEmpty ? x.tr("Not enough trips with a known temperature yet.") : input.tempNote])
        }
        struct Row { let i: Int; let km: Double; let avg: Double }
        let rows: [Row] = grouped(withTemp) { bin($0.1, tempEdges) }.compactMap { g in
            let list = g.items.map { $0.0 }
            let d = km(list)
            guard let a = x.avg(list), d >= 20 else { return nil }
            return Row(i: g.key, km: d, avg: a)
        }
        func label(_ i: Int) -> String { x.tempRange(at(tempEdges, i - 1), at(tempEdges, i)) }
        let bars = rows.map { Bar(label: label($0.i), sub: x.dist($0.km), values: [x.shown($0.avg)], texts: [x.consumption($0.avg)]) }
        var blocks: [Block] = [.bars(title: x.tr("Consumption by temperature"), note: x.per100, legend: [], rows: bars, color: 0)]
        // The coldest range against the range where the car uses least.
        let solid = rows.filter { $0.km >= 50 }
        if let best = minBy(solid, { $0.avg }), let cold = solid.first, cold.i < best.i, best.avg > 0 {
            let pct = ((cold.avg / best.avg - 1) * 100).roundToLong
            if pct > 0 { blocks.append(.callout(big: "+\(pct) %", text: x.tr("Consumption at {0} compared with {1}.", label(cold.i), label(best.i)))) }
        }
        let temps = withTemp.map { $0.1 }
        let kmAll = withTemp.reduce(0.0) { $0 + $1.0.distanceKm }
        let mean = withTemp.reduce(0.0) { $0 + $1.1 * $1.0.distanceKm } / kmAll
        return Page(
            title: title, subtitle: sub,
            stats: [Stat(value: x.temp(temps.min() ?? 0), label: x.tr("Coldest trip")), Stat(value: x.temp(mean), label: x.tr("Average while driving")),
                    Stat(value: x.temp(temps.max() ?? 0), label: x.tr("Warmest trip"))],
            blocks: blocks,
            notes: [
                x.tr("Temperature: the weather history (Open-Meteo) for the place the car is at now, at the hour each trip started. Ranges with little driving are left out."),
                x.tr("Cold weather costs range: the cabin and the battery are heated, and cold air and winter tyres give more drag."),
            ])
    }

    // ---------------- 3: speed ----------------

    private static func speed(_ x: Ctx, _ trips: [Trip], _ input: Input) -> Page {
        let edgesUnit = speedEdges(x.u.miles)
        let edges = edgesUnit.map { x.u.miles ? Double($0) / mi : Double($0) }
        let labels = rangeLabels(edgesUnit, x.u.miles ? "mph" : "km/h")
        let ok = trips.filter { x.usable($0) && ($0.avgSpeedKmh ?? 0.0) > 0 }
        var bySpeed: [Int: [Trip]] = [:]
        for t in ok { bySpeed[bin(t.avgSpeedKmh ?? 0, edges), default: []].append(t) }
        let bars = labels.indices.compactMap { i -> Bar? in
            let list = bySpeed[i] ?? []
            guard let a = x.avg(list) else { return nil }
            return Bar(label: labels[i], sub: "", values: [x.shown(a)], texts: [x.consumption(a)], side: x.dist(km(list)))
        }
        var blocks: [Block] = [.bars(title: x.tr("Consumption by average speed"), note: x.per100, legend: [], rows: bars, color: 0)]
        // Temperature against speed.
        let all = x.avg(ok)
        let withTemp: [(Trip, Double)] = ok.compactMap { t in input.tempAt(t.startMillis ?? 0).map { (t, $0) } }
        if withTemp.count >= 5, let all = all {
            var cells: [Int: [Trip]] = [:]
            for (t, temp) in withTemp { cells[bin(temp, tempRows) * 100 + bin(t.avgSpeedKmh ?? 0, edges), default: []].append(t) }
            let rows = (0...tempRows.count).compactMap { r -> GridRow? in
                let row = labels.indices.map { c -> Cell? in
                    let list = cells[r * 100 + c] ?? []
                    guard let a = x.avg(list) else { return nil }
                    let d = km(list)
                    return Cell(value: x.consumption(a), sub: x.dist(d), heat: min(max((a - all) / all / 0.3, -1.0), 1.0), weak: d < 50)
                }
                return row.allSatisfy { $0 == nil } ? nil : GridRow(label: x.tempRange(at(tempRows, r - 1), at(tempRows, r)), cells: row)
            }
            if !rows.isEmpty {
                let cols = labels.map { l in l.range(of: " ", options: .backwards).map { String(l[..<$0.lowerBound]) } ?? l }
                blocks.append(.grid(title: x.tr("Temperature × average speed"), note: x.per100 + " · " + x.tr("distance below"), cols: cols, rows: rows))
            }
        }
        let fastest = maxBy(ok) { $0.avgSpeedKmh ?? 0 }
        let sec = ok.reduce(0.0) { $0 + ($1.durationSec ?? 0.0) }
        var stats: [Stat] = []
        if sec > 0 { stats.append(Stat(value: x.speed(km(ok.filter { ($0.durationSec ?? 0.0) > 0 }) / (sec / 3600)), label: x.tr("Average speed"))) }
        if let f = fastest { stats.append(Stat(value: x.speed(f.avgSpeedKmh ?? 0), label: x.tr("Fastest trip (average)"))) }
        if let all = all { stats.append(Stat(value: x.consumption(all), label: x.per100)) }
        return Page(
            title: x.tr("Speed & temperature"), subtitle: x.tr("What the car uses at different average speeds"), stats: stats, blocks: blocks,
            notes: [x.tr("Speed is the average over a whole trip, stops included, so a motorway trip with queues counts as slower. Grey cells: little driving, so the figure says less.")])
    }

    // ---------------- 4: trip length and records ----------------

    private static func lengths(_ x: Ctx, _ trips: [Trip]) -> Page {
        let edgesUnit = lengthEdges(x.u.miles)
        let edges = edgesUnit.map { x.u.miles ? Double($0) / mi : Double($0) }
        let labels = rangeLabels(edgesUnit, x.u.miles ? "mi" : "km")
        var byLen: [Int: [Trip]] = [:]
        for t in trips { byLen[bin(t.distanceKm, edges), default: []].append(t) }
        let use = labels.indices.compactMap { i -> Bar? in
            let list = byLen[i] ?? []
            guard let a = x.avg(list) else { return nil }
            return Bar(label: labels[i], sub: "", values: [x.shown(a)], texts: [x.consumption(a)], side: x.dist(km(list.filter { x.usable($0) })))
        }
        let counts = labels.indices.map { i -> Bar in
            let list = byLen[i] ?? []
            let n = list.count
            return Bar(label: labels[i], sub: "", values: [Double(n)], texts: [x.tr("{0} trips", "\(n)") + " · \((Double(n) * 100.0 / Double(trips.count)).roundToLong) %"], side: x.dist(km(list)))
        }
        // Records.
        var rec: [Fact] = []
        func on(_ t: Trip) -> String { x.day(t.startMillis ?? 0) }
        if let t = maxBy(trips, { $0.distanceKm }) { rec.append(Fact(label: x.tr("Longest trip"), value: x.dist(t.distanceKm) + " · " + on(t))) }
        if let t = maxBy(trips.filter { ($0.durationSec ?? 0.0) > 0 }, { $0.durationSec ?? 0 }) {
            rec.append(Fact(label: x.tr("Longest time at the wheel"), value: x.dur((t.durationSec ?? 0) / 60) + " · " + on(t)))
        }
        if let d = maxBy(grouped(trips) { x.dayKey($0.startMillis ?? 0) }, { km($0.items) }) {
            rec.append(Fact(label: x.tr("Longest day"), value: x.dist(km(d.items)) + " · " + x.tr("{0} trips", "\(d.items.count)") + " · " + on(d.items[0])))
        }
        if let m = maxBy(grouped(trips) { x.monthKey($0.startMillis ?? 0) }, { km($0.items) }) {
            rec.append(Fact(label: x.tr("Busiest month"), value: x.month(m.items[0].startMillis ?? 0) + " · " + x.dist(km(m.items))))
        }
        let fair = trips.filter { x.usable($0) && $0.distanceKm >= 10 }
        func per(_ t: Trip) -> Double { (x.energy(t) ?? 0) / t.distanceKm * 100 }
        if let t = minBy(fair, per) { rec.append(Fact(label: x.tr("Most efficient trip"), value: x.consumption(per(t)) + " " + x.per100 + " · " + x.dist(t.distanceKm) + " · " + on(t))) }
        if let t = maxBy(fair, per) { rec.append(Fact(label: x.tr("Thirstiest trip"), value: x.consumption(per(t)) + " " + x.per100 + " · " + x.dist(t.distanceKm) + " · " + on(t))) }
        if let t = maxBy(trips.filter { ($0.avgSpeedKmh ?? 0.0) > 0 && $0.distanceKm >= 10 }, { $0.avgSpeedKmh ?? 0 }) {
            rec.append(Fact(label: x.tr("Highest average speed"), value: x.speed(t.avgSpeedKmh ?? 0) + " · " + x.dist(t.distanceKm) + " · " + on(t)))
        }
        let sorted = trips.map { $0.distanceKm }.sorted()
        let median = sorted[sorted.count / 2]
        let shortShare = (Double(trips.filter { $0.distanceKm < edges[1] }.count) * 100.0 / Double(trips.count)).roundToLong
        var blocks: [Block] = []
        if !use.isEmpty { blocks.append(.bars(title: x.tr("Consumption by trip length"), note: x.per100, legend: [], rows: use, color: 2)) }
        blocks.append(.bars(title: x.tr("How long the trips are"), note: "", legend: [], rows: counts, color: 0))
        blocks.append(.facts(title: x.tr("Records"), rows: rec))
        let under = labels[1].components(separatedBy: "–").last ?? labels[1]
        return Page(
            title: x.tr("Trip length & records"), subtitle: x.tr("Short trips, long trips and the ones that stand out"),
            stats: [Stat(value: x.dist(median), label: x.tr("Typical trip (median)")), Stat(value: "\(shortShare) %", label: x.tr("Trips under {0}", under)),
                    Stat(value: x.dist(sorted[sorted.count - 1]), label: x.tr("Longest trip"))],
            blocks: blocks,
            notes: [x.tr("Short trips use more per km: the cabin and the battery are warmed up first, and that energy is spread over few kilometres. Most efficient and thirstiest count trips of {0} or more.", x.dist(10.0))])
    }

    // ---------------- 5: charging ----------------

    private static func charging(_ x: Ctx, _ trips: [Trip], _ input: Input) -> Page {
        let all = stableSorted(input.charges) { $0.start < $1.start }
        func sum(_ list: [Charge]) -> Double { list.reduce(0.0) { $0 + $1.kwh } }
        func costOf(_ list: [Charge]) -> Double { list.reduce(0.0) { $0 + $1.kwh * ($1.price ?? 0) } }
        let kwh = sum(all)
        let ac = all.filter { !$0.dc }
        let dc = all.filter { $0.dc }
        func money(_ v: Double) -> String { (v >= 100 ? n0(v) : Fmt.fixed(v, 2)) + " " + input.currency }
        func pw(_ list: [Charge]) -> String {
            let h = list.reduce(0.0) { $0 + Double($1.end - $1.start) / 3_600_000.0 }
            return h > 0.05 ? f1(sum(list) / h) + " kW" : "—"
        }
        let priced = all.filter { $0.price != nil }
        let cost = costOf(priced)
        let n = Double(all.count)
        var facts: [Fact] = []
        facts.append(Fact(label: x.tr("Sessions AC / DC"), value: "\(ac.count) / \(dc.count)"))
        facts.append(Fact(label: x.tr("Energy AC / DC"), value: "\(n0(sum(ac))) / \(n0(sum(dc))) kWh"))
        facts.append(Fact(label: x.tr("Average power AC / DC"), value: "\(pw(ac)) / \(pw(dc))"))
        if let peak = all.compactMap({ $0.peakKw }).max() { facts.append(Fact(label: x.tr("Highest power seen"), value: f1(peak) + " kW")) }
        facts.append(Fact(label: x.tr("Average start → end"),
                          value: "\((all.reduce(0.0) { $0 + $1.startPct } / n).roundToLong) % → \((all.reduce(0.0) { $0 + $1.endPct } / n).roundToLong) %"))
        facts.append(Fact(label: x.tr("Average session"), value: f1(kwh / n) + " kWh · " + x.dur(all.reduce(0.0) { $0 + Double($1.end - $1.start) / 60_000.0 } / n)))
        if let big = maxBy(all, { $0.kwh }) { facts.append(Fact(label: x.tr("Biggest session"), value: f1(big.kwh) + " kWh · " + x.day(big.start))) }
        let days = max(Double(all[all.count - 1].start - all[0].start) / 86_400_000.0, 1.0)
        if all.count > 1 { facts.append(Fact(label: x.tr("Days between charges"), value: f1(days / Double(all.count - 1)))) }
        if !priced.isEmpty && kwh > 0 {
            let pricedKwh = sum(priced)
            if pricedKwh > 0 { facts.append(Fact(label: x.tr("Average price"), value: Fmt.fixed(cost / pricedKwh, 2) + " \(input.currency)/kWh")) }
            // What a distance costs: the price of the energy, and what the car uses per km.
            if let use = x.avg(trips), pricedKwh > 0 {
                let per = cost / pricedKwh * use
                facts.append(Fact(label: x.tr(x.u.miles ? "Cost per 100 mi" : "Cost per 100 km"), value: money(x.u.miles ? per / mi : per)))
            }
        }
        if let h = input.health { facts.append(Fact(label: x.tr("Battery health (estimate)"), value: "\(h.roundToLong) %")) }

        let byMonth = Array(grouped(all) { x.monthKey($0.start) }.suffix(24)).map { m -> Bar in
            let e = sum(m.items)
            let c = costOf(m.items.filter { $0.price != nil })
            return Bar(label: x.month(m.items[0].start), sub: x.tr("{0} sessions", "\(m.items.count)"), values: [e], texts: ["\(n0(e)) kWh"], side: c > 0 ? "≈ " + money(c) : "")
        }
        // Where: home, the places the user named, and everything else by kind of charger.
        func place(_ c: Charge) -> String { c.kind == "home" ? x.tr("Home") : c.kind == "known" ? c.place : x.tr(c.dc ? "Fast chargers away" : "Other chargers away") }
        var order: [String] = []
        var byPlace: [String: [Charge]] = [:]
        for c in all {
            let p = place(c)
            if byPlace[p] == nil { order.append(p) }
            byPlace[p, default: []].append(c)
        }
        let places = stableSorted(order) { sum(byPlace[$0] ?? []) > sum(byPlace[$1] ?? []) }.prefix(8).map { name -> Bar in
            let list = byPlace[name] ?? []
            let e = sum(list)
            let c = costOf(list.filter { $0.price != nil })
            return Bar(label: name, sub: x.tr("{0} sessions", "\(list.count)"), values: [e], texts: ["\(n0(e)) kWh · \((e / kwh * 100).roundToLong) %"], side: c > 0 ? "≈ " + money(c) : "")
        }
        // How full the battery was when charging started.
        let startBins = [0, 20, 40, 60, 80, 101]
        let starts = (0..<(startBins.count - 1)).map { i -> Bar in
            let count = all.filter { $0.startPct >= Double(startBins[i]) && $0.startPct < Double(startBins[i + 1]) }.count
            return Bar(label: "\(startBins[i])–\(min(startBins[i + 1], 100)) %", sub: "", values: [Double(count)], texts: [x.tr("{0} sessions", "\(count)")])
        }
        var blocks: [Block] = []
        if !ac.isEmpty && !dc.isEmpty && kwh > 0 { blocks.append(.mix(title: x.tr("Charging energy mix"), parts: [Part(label: "AC", share: sum(ac) / kwh), Part(label: "DC", share: sum(dc) / kwh)])) }
        blocks.append(.facts(title: x.tr("Charging in figures"), rows: facts))
        blocks.append(.bars(title: x.tr("Energy charged per month"), note: "", legend: [], rows: byMonth, color: 0))
        blocks.append(.bars(title: x.tr("Where you charge"), note: "", legend: [], rows: Array(places), color: 1))
        blocks.append(.bars(title: x.tr("Battery level when charging starts"), note: "", legend: [], rows: starts, color: 2))
        var notes = [x.tr("Energy is what went into the battery: measured by the car when it reports it, otherwise worked out from the % charged and the battery size. Losses in the charger and cable are not counted.")]
        if priced.isEmpty { notes.append(x.tr("Set your prices in the charging log on the Charging tab to see costs here.")) }
        else if priced.count < all.count { notes.append(x.tr("Costs use the prices set in the charging log; {0} of {1} sessions have a price.", "\(priced.count)", "\(all.count)")) }
        else { notes.append(x.tr("Costs use the prices set in the charging log.")) }
        return Page(
            title: x.tr("Charging"), subtitle: x.tr("Every charging session LionFlow has seen, {0} – {1}", x.day(all[0].start), x.day(all[all.count - 1].start)),
            stats: [Stat(value: "\(all.count)", label: x.tr("Charging sessions")), Stat(value: "\(n0(kwh)) kWh", label: x.tr("Energy charged")),
                    !priced.isEmpty ? Stat(value: "≈ " + money(cost), label: x.tr("Estimated cost")) : Stat(value: pw(all), label: x.tr("Average power"))],
            blocks: blocks, notes: notes)
    }
}

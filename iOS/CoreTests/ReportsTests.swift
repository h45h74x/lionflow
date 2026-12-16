import XCTest
@testable import LionFlowCore

/// The same cases as the Android app's ReportsTest.kt: both apps must show the same figures.
final class ReportsTests: XCTestCase {
    private let utc = TimeZone(identifier: "UTC")!
    private let day: Int64 = 86_400_000
    // 1 June 2026 00:00 UTC, a Monday.
    private let start: Int64 = 1_780_272_000_000

    private func trips() -> [Trip] {
        (0..<40).map { i in
            // Short slow trips and long fast ones, a few a day.
            let long = i % 4 == 0
            let km = long ? 80.0 : 8.0
            let kwh = long ? 18.0 : 2.2
            let speed = long ? 90.0 : 30.0
            let at = start + Int64(i) * day / 2 + 8 * 3_600_000
            return Trip(id: "t\(i)", startMillis: at, endMillis: at + Int64(km / speed * 3_600_000), distanceKm: km, durationSec: km / speed * 3600,
                        kwh: kwh, avgKwhPer100: kwh / km * 100, avgSpeedKmh: speed)
        }
    }

    private func input(_ charges: [Reports.Charge] = [], _ temp: @escaping (Int64) -> Double? = { _ in nil }) -> Reports.Input {
        Reports.Input(trips: trips(), charges: charges, tempAt: temp, carName: "My Peugeot", batteryKwh: 73.0, fuel: false, currency: "kr")
    }

    private var units: Reports.Units { Reports.Units(miles: false, fahrenheit: false, locale: Locale(identifier: "en_US"), zone: utc) }

    private func bars(_ page: Reports.Page) -> [[Reports.Bar]] {
        page.blocks.compactMap { if case .bars(_, _, _, let rows, _) = $0 { return rows } else { return nil } }
    }

    func testMPGFuelReport() {
        let t = Trip(id: "fuel", startMillis: start, endMillis: start + 3_600_000, distanceKm: 100,
                     durationSec: 3600, kwh: nil, avgKwhPer100: nil, avgSpeedKmh: 100, liters: 10)
        let input = Reports.Input(trips: [t], charges: [], tempAt: { _ in 10 }, carName: "Car", batteryKwh: nil, fuel: true, currency: "£")
        var mpg = units
        mpg.fuelEconomyUnit = "mpg"
        let metric = Reports.build(input, units)
        let imperial = Reports.build(input, mpg)
        XCTAssertEqual(metric.pages.first?.stats[1].value, "10.0")
        XCTAssertEqual(imperial.pages.first?.stats[1].value, "28.2")
        XCTAssertEqual(imperial.pages.first?.stats[1].label, "MPG")
        // The month chart of consumption (the first chart is the distance per month).
        XCTAssertTrue(bars(imperial.pages[0]).joined().contains { $0.texts == ["28.2"] })
        XCTAssertFalse(bars(metric.pages[0]).joined().contains { $0.texts == ["28.2"] })
    }

    func testOverviewAddsUp() {
        let r = Reports.build(input(), units)
        XCTAssertEqual(r.head, "MY PEUGEOT / 73 kWh")
        XCTAssertEqual(r.pages.count, 4)
        let p = r.pages[0]
        XCTAssertEqual(p.stats.map { $0.value }, ["1,040 km", "23.7", "40"])
        XCTAssertEqual(bars(p)[0].map { $0.label }, ["Jun 2026"])
        let weekdays = bars(p).first { $0.count == 7 }
        XCTAssertEqual(weekdays?.first?.label, "Monday")
        XCTAssertEqual(weekdays?.last?.label, "Sunday")
    }

    func testTemperaturePageNeedsTemperatures() {
        XCTAssertTrue(Reports.build(input(), units).pages[1].blocks.isEmpty)
        let cut = start + 10 * day
        let r = Reports.build(input([], { $0 < cut ? -3.0 : 17.0 }), units).pages[1]
        XCTAssertEqual(bars(r)[0].map { $0.label }, ["-5–0°C", "15–20°C"])
        XCTAssertEqual(r.stats[0].value, "-3°C")
        let f = Reports.build(input([], { _ in -3.0 }), Reports.Units(miles: true, fahrenheit: true, locale: Locale(identifier: "en_US"), zone: utc)).pages[1]
        XCTAssertEqual(bars(f)[0][0].label, "23–32°F")
    }

    func testSpeedAndLengthBins() {
        let r = Reports.build(input(), units)
        XCTAssertEqual(bars(r.pages[2])[0].map { $0.label }, ["0–40 km/h", "70–100 km/h"])
        XCTAssertEqual(bars(r.pages[2])[0].map { $0.texts[0] }, ["27.5", "22.5"])
        XCTAssertEqual(bars(r.pages[3])[0].map { $0.label }, ["5–10 km", "50–100 km"])
        XCTAssertEqual(r.pages[3].stats[1].value, "75 %")
    }

    func testChargingPage() {
        let charges = [
            Reports.Charge(start: start, end: start + 4 * 3_600_000, startPct: 20, endPct: 60, kwh: 29, peakKw: 7.4, dc: false, kind: "home", place: "Home", price: 1.0),
            Reports.Charge(start: start + 3 * day, end: start + 3 * day + 1_800_000, startPct: 10, endPct: 80, kwh: 51, peakKw: 120, dc: true, kind: "public", place: "Ionity", price: nil),
        ]
        let p = Reports.build(input(charges), units).pages.last!
        XCTAssertEqual(p.stats.map { $0.value }, ["2", "80 kWh", "≈ 29.00 kr"])
        var share = 0.0
        var facts: [String: String] = [:]
        for b in p.blocks {
            if case .mix(_, let parts) = b { share = parts[0].share }
            if case .facts(_, let rows) = b { for row in rows { facts[row.label] = row.value } }
        }
        XCTAssertEqual(share, 0.3625, accuracy: 1e-9)
        XCTAssertEqual(facts["Sessions AC / DC"], "1 / 1")
        XCTAssertEqual(facts["Average power AC / DC"], "7.3 kW / 102.0 kW")
    }

    func testNothingToShow() {
        let none = Reports.Input(trips: [], charges: [], tempAt: { _ in nil }, carName: "Car", batteryKwh: nil, fuel: false, currency: "kr")
        XCTAssertTrue(Reports.build(none, units).pages.isEmpty)
    }
}

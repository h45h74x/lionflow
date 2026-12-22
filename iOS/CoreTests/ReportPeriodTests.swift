import XCTest
@testable import LionFlowCore

final class ReportPeriodTests: XCTestCase {
    private let zone = TimeZone(identifier: "Europe/Oslo")!
    private func at(_ y: Int, _ m: Int, _ d: Int, _ h: Int = 0) -> Int64 {
        var cal = Calendar(identifier: .gregorian); cal.timeZone = zone
        let date = cal.date(from: DateComponents(year: y, month: m, day: d, hour: h))!
        return Int64((date.timeIntervalSince1970 * 1000).rounded())
    }

    func testMonthsAndYears() {
        let now = at(2026, 12, 16, 9)
        let m = ReportPeriod.range(ReportPeriod.lastMonth, now: now, zone: zone)
        XCTAssertEqual(m?.0, at(2026, 11, 1)); XCTAssertEqual(m?.1, at(2026, 12, 1))
        let y = ReportPeriod.range(ReportPeriod.lastYear, now: now, zone: zone)
        XCTAssertEqual(y?.0, at(2025, 1, 1)); XCTAssertEqual(y?.1, at(2026, 1, 1))
        XCTAssertEqual(ReportPeriod.range(ReportPeriod.thisMonth, now: now, zone: zone)?.0, at(2026, 12, 1))
    }

    func testPickedDatesTakeWholeDays() {
        let now = at(2026, 12, 16, 9)
        let r = ReportPeriod.range(ReportPeriod.custom, now: now, from: at(2026, 3, 5, 14), to: at(2026, 3, 7, 8), zone: zone)
        XCTAssertEqual(r?.0, at(2026, 3, 5)); XCTAssertEqual(r?.1, at(2026, 3, 8))
        XCTAssertTrue(ReportPeriod.contains(r, at(2026, 3, 7, 23)))
        XCTAssertNil(ReportPeriod.range(ReportPeriod.custom, now: now, from: at(2026, 3, 7), to: at(2026, 3, 5), zone: zone))
        XCTAssertNil(ReportPeriod.range(ReportPeriod.all, now: now, zone: zone))
    }
}

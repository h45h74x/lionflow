import XCTest
@testable import LionFlowCore

final class ChargeTimesTests: XCTestCase {
    private func t(_ h: Int, _ m: Int = 0) -> Int { h * 60 + m }
    // EDF "heures creuses" at midday and from 1 at night.
    private var edf: [ChargeTimes.Window] { [ChargeTimes.Window(t(1), t(7)), ChargeTimes.Window(t(12), t(14))] }

    func testInsideEitherWindow() {
        XCTAssertTrue(ChargeTimes.inside(t(3), edf))
        XCTAssertTrue(ChargeTimes.inside(t(13, 30), edf))
        XCTAssertFalse(ChargeTimes.inside(t(7), edf))
        XCTAssertFalse(ChargeTimes.inside(t(0, 30), edf))
    }

    func testNextStartIsTheNextWindowToOpen() {
        XCTAssertEqual(ChargeTimes.nextStart(t(7), edf), t(12))
        XCTAssertEqual(ChargeTimes.nextStart(t(14), edf), t(1))
        XCTAssertEqual(ChargeTimes.nextStart(t(1), edf), t(12))   // a window opening now counts as tomorrow's
        XCTAssertEqual(ChargeTimes.nextStart(t(10), [ChargeTimes.Window(t(22), t(6))]), t(22))
    }

    func testCurrentOrNext() {
        XCTAssertEqual(ChargeTimes.currentOrNext(t(12, 30), edf), edf[1])
        XCTAssertEqual(ChargeTimes.currentOrNext(t(9), edf), edf[1])
        XCTAssertEqual(ChargeTimes.currentOrNext(t(20), edf), edf[0])
    }

    func testWindowsFromSettings() {
        var s = AppSettings()
        XCTAssertEqual(ChargeTimes.windows(s), [])
        s.chargeWindowOn = true
        XCTAssertEqual(ChargeTimes.windows(s).count, 1)
        s.chargeWindow2On = true
        XCTAssertEqual(ChargeTimes.windows(s), [ChargeTimes.Window(22 * 60, 6 * 60), ChargeTimes.Window(12 * 60, 14 * 60)])
    }

    // 1 = Monday … 7 = Sunday. Night hours every day, and extra cheap hours at midday on the weekend only.
    func testWeekendOnlyWindow() {
        let ws = [ChargeTimes.Window(t(1), t(7)), ChargeTimes.Window(t(11), t(17), ChargeTimes.weekends)]
        XCTAssertFalse(ChargeTimes.inside(t(12), 3, ws))
        XCTAssertTrue(ChargeTimes.inside(t(12), 6, ws))
        XCTAssertTrue(ChargeTimes.inside(t(3), 3, ws))
        XCTAssertEqual(ChargeTimes.nextStart(t(7), 3, ws), t(1))    // Wednesday morning: the night, not midday
        XCTAssertEqual(ChargeTimes.nextStart(t(7), 6, ws), t(11))   // Saturday morning: midday
        XCTAssertEqual(ChargeTimes.nextStart(t(17), 7, ws), t(1))
        XCTAssertEqual(ChargeTimes.currentOrNext(t(9), 2, ws), ws[0])
        XCTAssertEqual(ChargeTimes.currentOrNext(t(9), 6, ws), ws[1])
    }

    func testWeekdayWindowOverMidnight() {
        let w = ChargeTimes.Window(t(23), t(6), ChargeTimes.weekdays)
        XCTAssertTrue(ChargeTimes.inside(t(2), 6, w))     // Friday night into Saturday
        XCTAssertFalse(ChargeTimes.inside(t(23, 30), 6, w))
        XCTAssertFalse(ChargeTimes.inside(t(2), 1, w))    // Sunday night into Monday
        XCTAssertTrue(ChargeTimes.inside(t(23, 30), 1, w))
        XCTAssertEqual(ChargeTimes.minutesUntilStart(t(7), 6, w), 2 * 1440 + 16 * 60)   // Saturday 07:00 → Monday 23:00
        XCTAssertEqual(ChargeTimes.dayNow(Date(timeIntervalSince1970: 1_798_286_400)), 6)   // noon on 26 Dec 2026, a Saturday
    }

    func testEveryDayIsAsBefore() {
        XCTAssertEqual(ChargeTimes.inside(t(3), 3, edf), ChargeTimes.inside(t(3), edf))
        XCTAssertEqual(ChargeTimes.nextStart(t(7), 4, edf), ChargeTimes.nextStart(t(7), edf))
    }
}

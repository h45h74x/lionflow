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
}

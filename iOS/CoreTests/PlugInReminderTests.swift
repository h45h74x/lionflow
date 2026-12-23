import XCTest
@testable import LionFlowCore

/// The same cases as Android's PlugInReminderTest.kt.
final class PlugInReminderTests: XCTestCase {
    private func t(_ h: Int, _ m: Int = 0) -> Int { h * 60 + m }

    func testDueFromTheTimeForThreeHoursOncePerDay() {
        XCTAssertNil(PlugInReminder.dueDay(nowMin: t(21, 29), today: 100, at: t(21, 30), lastDay: nil))
        XCTAssertEqual(PlugInReminder.dueDay(nowMin: t(21, 30), today: 100, at: t(21, 30), lastDay: nil), 100)
        XCTAssertEqual(PlugInReminder.dueDay(nowMin: t(23, 45), today: 100, at: t(21, 30), lastDay: 99), 100)
        XCTAssertNil(PlugInReminder.dueDay(nowMin: t(23, 45), today: 100, at: t(21, 30), lastDay: 100))
        XCTAssertNil(PlugInReminder.dueDay(nowMin: t(0, 31), today: 101, at: t(21, 30), lastDay: nil))
    }

    func testATimeBeforeMidnightIsStillThatDaysReminderAfterMidnight() {
        XCTAssertEqual(PlugInReminder.dueDay(nowMin: t(0, 30), today: 101, at: t(23, 0), lastDay: 99), 100)
        XCTAssertNil(PlugInReminder.dueDay(nowMin: t(0, 30), today: 101, at: t(23, 0), lastDay: 100))
    }

    func testOnlyWhenUnpluggedAndBelowTheLevel() {
        XCTAssertTrue(PlugInReminder.needsPlugging(energyType: "Electric", plugged: false, batteryPct: 32, belowPct: 40))
        XCTAssertFalse(PlugInReminder.needsPlugging(energyType: "Electric", plugged: true, batteryPct: 32, belowPct: 40))
        XCTAssertFalse(PlugInReminder.needsPlugging(energyType: "Electric", plugged: false, batteryPct: 40, belowPct: 40))
        XCTAssertFalse(PlugInReminder.needsPlugging(energyType: "Fuel", plugged: false, batteryPct: 10, belowPct: 40))
        XCTAssertFalse(PlugInReminder.needsPlugging(energyType: "Hybrid", plugged: false, batteryPct: nil, belowPct: 40))
    }

    func testLocalDayCountsDaysSince1970() {
        var c = DateComponents(); c.year = 1970; c.month = 1; c.day = 2; c.hour = 12
        XCTAssertEqual(PlugInReminder.localDay(Calendar.current.date(from: c)!), 1)
    }

    func testSettingsKeepTheReminder() {
        var s = AppSettings()
        XCTAssertFalse(s.notifyPlugIn)
        s.notifyPlugIn = true; s.plugInAt = 22 * 60; s.plugInBelowPct = 30
        let back = AppSettings(s.toJSON())
        XCTAssertTrue(back.notifyPlugIn)
        XCTAssertEqual(back.plugInAt, 22 * 60)
        XCTAssertEqual(back.plugInBelowPct, 30)
    }
}

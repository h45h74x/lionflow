import XCTest
@testable import LionFlowCore

final class CampPlanTests: XCTestCase {
    private let now: Int64 = 1_800_000_000_000

    private func step(moving: Bool = false, ignition: String? = "Stop", pct: Double? = 60, on: Bool = false,
                      min: Int = 20, lastSend: Int64 = 0) -> CampPlan.Step {
        CampPlan.next(moving: moving, ignition: ignition, batteryPct: pct, preheating: on, minPct: min, lastSend: lastSend, now: now)
    }

    func testStartsAgainWhenPreHeatingHasStopped() {
        XCTAssertEqual(step(), .start)
        XCTAssertEqual(step(lastSend: now - 7 * 60_000), .start)
    }

    func testWaitsWhilePreHeatingRunsOrWasJustAskedFor() {
        XCTAssertEqual(step(on: true), .wait)
        XCTAssertEqual(step(lastSend: now - 2 * 60_000), .wait)
    }

    /** A start the car didn't take is tried again after 90 seconds, not after a whole round. */
    func testAStartTheCarDidNotTakeIsTriedAgainSoon() {
        let failedAt = now - 60_000
        let last = CampPlan.lastSendAfterFail(now: failedAt)
        XCTAssertEqual(step(lastSend: last), .wait, "one minute after the failed try")
        XCTAssertEqual(CampPlan.next(moving: false, ignition: "Stop", batteryPct: 60, preheating: false, minPct: 20, lastSend: last, now: failedAt + 91_000), .start)
    }

    func testEndsWhenDrivenOrAtTheBatteryLimit() {
        XCTAssertEqual(step(moving: true), .end("Camp mode ended: the car is being driven."))
        XCTAssertEqual(step(ignition: "Drive", on: true), .end("Camp mode ended: the car is being driven."))
        XCTAssertEqual(step(pct: 20, on: true), .end("Camp mode ended: the battery is at 20 % (your limit is 20 %)."))
        XCTAssertEqual(step(pct: 21), .start)
        XCTAssertEqual(step(pct: nil), .start)
    }

    func testTheEndTextsAreTranslated() throws {
        let here = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
        let android = here.deletingLastPathComponent().deletingLastPathComponent().appendingPathComponent("Android/app/src/main/assets/l10n.tsv")
        L10n.load([try String(contentsOf: android, encoding: .utf8)])
        defer { L10n.setPreference("en") }
        L10n.setPreference("nb")
        XCTAssertEqual(tr("Camp mode ended: the battery is at 20 % (your limit is 20 %)."), "Campingmodus avsluttet: batteriet er på 20 % (grensen din er 20 %).")
        XCTAssertEqual(tr("Start again"), "Start igjen")
        XCTAssertEqual(tr("Next notification at 01:40"), "Neste varsel kl. 01:40")
    }

    func testTheReminderComesOneRoundLaterButNeverInThePast() {
        XCTAssertEqual(CampPlan.reminderAt(lastSend: now, roundMin: 20, now: now), now + 20 * 60_000)
        XCTAssertEqual(CampPlan.reminderAt(lastSend: now - 60 * 60_000, roundMin: 20, now: now), now + 60_000)
    }
}

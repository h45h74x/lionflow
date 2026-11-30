import XCTest
@testable import LionFlowCore

final class Battery12Tests: XCTestCase {
    func testLabels() {
        XCTAssertEqual(Battery12.label(12.6), "12.6 V")
        XCTAssertEqual(Battery12.label(82.5), "83 %")
    }

    func testLowThresholds() {
        XCTAssertFalse(Battery12.isLow(12.4))
        XCTAssertFalse(Battery12.isLow(14.1)) // driving / charging
        XCTAssertTrue(Battery12.isLow(11.9))
        XCTAssertFalse(Battery12.isLow(0)) // no reading, not a flat battery
        XCTAssertTrue(Battery12.isLow(35))
        XCTAssertFalse(Battery12.isLow(80))
    }

    func testRememberedReading() throws {
        let d = UserDefaults(suiteName: "Battery12Tests")!
        d.removePersistentDomain(forName: "Battery12Tests")
        XCTAssertNil(Battery12.lowNow(d))
        Battery12.note(try JSONObject(#"{"battery":{"voltage":11.7}}"#), d)
        XCTAssertEqual(Battery12.lowNow(d), 11.7)
        Battery12.note(try JSONObject(#"{"battery":{"voltage":12.5}}"#), d)
        XCTAssertNil(Battery12.lowNow(d))
        Battery12.note(try JSONObject(#"{"battery":{"voltage":null}}"#), d)
        XCTAssertNil(Battery12.lowNow(d))
    }
}

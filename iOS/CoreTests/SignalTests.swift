import XCTest
@testable import LionFlowCore

/// The car's mobile signal: read from its position, shown as 0 to 5 bars like a phone (as SignalTest.kt on Android).
final class SignalTests: XCTestCase {
    func testBarsLikeAPhone() {
        XCTAssertEqual(Signal.bars(0), 0)
        XCTAssertEqual(Signal.bars(7), 1)   // "7 - bad" in another app
        XCTAssertEqual(Signal.bars(9), 1)
        XCTAssertEqual(Signal.bars(10), 2)
        XCTAssertEqual(Signal.bars(17), 3)
        XCTAssertEqual(Signal.bars(24), 4)
        XCTAssertEqual(Signal.bars(31), 5)
        XCTAssertNil(Signal.bars(99))       // unknown
        XCTAssertNil(Signal.bars(-1))
        XCTAssertNil(Signal.bars(nil))
    }

    func testReadFromThePosition() throws {
        func parse(_ q: String) throws -> VehicleStatus {
            VehicleStatus.parse(try JSONObject("{\"lastPosition\":{\"properties\":{\"signalQuality\":\(q)}}}"), nil)
        }
        XCTAssertEqual(try parse("7").signalQuality, 7)
        XCTAssertNil(try parse("99").signalQuality)
        XCTAssertNil(try parse("null").signalQuality)
    }
}

import XCTest
@testable import LionFlowCore

/// The car's GPS signal quality, read from its last position (as SignalTest.kt on Android).
final class SignalTests: XCTestCase {
    func testReadFromThePosition() throws {
        func parse(_ q: String) throws -> VehicleStatus {
            VehicleStatus.parse(try JSONObject("{\"lastPosition\":{\"properties\":{\"signalQuality\":\(q)}}}"), nil)
        }
        XCTAssertEqual(try parse("7").signalQuality, 7)
        XCTAssertEqual(try parse("9").signalQuality, 9)
        XCTAssertNil(try parse("99").signalQuality)
        XCTAssertNil(try parse("null").signalQuality)
    }
}

import XCTest
@testable import LionFlowCore

final class EngineTempsTests: XCTestCase {
    private func car(_ thermic: String) throws -> JSONObject {
        try JSONObject(#"{"engines":[{"type":"Thermic","extension":{"thermic":"# + thermic + "}}]}")
    }

    func testCoolantAndOil() throws {
        let j = try car(#"{"coolant":{"temp":88},"oil":{"temp":94.5}}"#)
        XCTAssertEqual(EngineTemps.coolant(j), 88)
        XCTAssertEqual(EngineTemps.oil(j), 94.5)
    }

    func testNotSent() throws {
        XCTAssertNil(EngineTemps.coolant(JSONObject()))
        XCTAssertNil(EngineTemps.oil(try car(#"{"coolant":{"temp":88}}"#)))
        XCTAssertNil(EngineTemps.coolant(try car(#"{"coolant":{"temp":null}}"#)))
    }

    func testNoReadingCodes() throws {
        XCTAssertNil(EngineTemps.coolant(try car(#"{"coolant":{"temp":-40}}"#)))
        XCTAssertNil(EngineTemps.oil(try car(#"{"oil":{"temp":255}}"#)))
    }

    func testAppLockIsOnUnlessTurnedOff() throws {
        XCTAssertTrue(AppSettings(JSONObject()).appLock)
        XCTAssertFalse(AppSettings(try JSONObject(#"{"appLock":false}"#)).appLock)
    }
}

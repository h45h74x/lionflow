import XCTest
@testable import LionFlowCore

/// The dot next to "Updated …": the same cases as the Android app's CarLinkTest.
final class CarLinkTests: XCTestCase {
    private let now: Int64 = 1_800_000_000_000
    private let min: Int64 = 60_000

    func testFreshWithinAnHour() { XCTAssertEqual(CarLink.level(updatedAt: now - 59 * min, now: now, moving: false, unreachable: false, statusMissing: false), .fresh) }
    func testOldAfterAnHour() { XCTAssertEqual(CarLink.level(updatedAt: now - 61 * min, now: now, moving: false, unreachable: false, statusMissing: false), .old) }
    func testLostAfterADay() { XCTAssertEqual(CarLink.level(updatedAt: now - 25 * 60 * min, now: now, moving: false, unreachable: false, statusMissing: false), .lost) }
    func testMovingIsFresh() { XCTAssertEqual(CarLink.level(updatedAt: now - 5 * 60 * min, now: now, moving: true, unreachable: false, statusMissing: false), .fresh) }
    func testUnreachableIsLost() { XCTAssertEqual(CarLink.level(updatedAt: now, now: now, moving: false, unreachable: true, statusMissing: false), .lost) }
    func testNothingWithoutReport() { XCTAssertNil(CarLink.level(updatedAt: nil, now: now, moving: false, unreachable: false, statusMissing: false)) }
    func testNothingWithoutLiveData() { XCTAssertNil(CarLink.level(updatedAt: now, now: now, moving: false, unreachable: true, statusMissing: true)) }
}

import XCTest
@testable import LionFlowCore

final class TripEditsTests: XCTestCase {
    private let h: Int64 = 3_600_000

    private func trip(_ id: String, _ start: Int64, _ end: Int64, _ km: Double, _ kwh: Double?) -> Trip {
        Trip(id: id, startMillis: start, endMillis: end, distanceKm: km, durationSec: Double(end - start) / 1000, kwh: kwh,
             avgKwhPer100: kwh.map { $0 / km * 100 }, avgSpeedKmh: 1, energyEstimated: true)
    }

    func testDeleteAndCorrectSurviveARoundTrip() {
        var e = TripEdits(nil)
        e.deleted.append("b")
        // A 2 km drive the server says lasted 264 hours: corrected to 20 minutes.
        e.edits["a"] = TripEdits.Edit(end: 1_000_000 + 20 * 60_000, kwh: 0.5)
        let again = TripEdits(e.toJson())
        let list = [trip("a", 1_000_000, 1_000_000 + 264 * h, 2, nil), trip("b", 0, h, 10, 2), trip("c", 0, h, 30, 5)]
        let out = again.apply(list)
        XCTAssertEqual(out.map { $0.id }, ["a", "c"])
        XCTAssertEqual(out[0].durationSec!, 1200, accuracy: 0.001)
        XCTAssertEqual(out[0].avgSpeedKmh!, 6, accuracy: 0.001)
        XCTAssertEqual(out[0].avgKwhPer100!, 25, accuracy: 0.001)
        XCTAssertFalse(out[0].energyEstimated)
        XCTAssertEqual(out[1], list[2])
    }

    func testDistanceOnlyKeepsTheCarsEnergy() {
        let out = TripEdits.apply(trip("a", 0, h, 10, 2), TripEdits.Edit(km: 20))
        XCTAssertEqual(out.avgKwhPer100!, 10, accuracy: 0.001)
        XCTAssertEqual(out.avgSpeedKmh!, 20, accuracy: 0.001)
        XCTAssertNil(TripEdits.apply(trip("b", 0, h, 10, nil), TripEdits.Edit(kwh: 0)).avgKwhPer100)
    }

    func testBrokenTextIsEmpty() {
        XCTAssertTrue(TripEdits("not json").isEmpty)
        XCTAssertTrue(TripEdits("").isEmpty)
    }
}

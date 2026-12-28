import XCTest
@testable import LionFlowCore

/// The same cases as the Android app's TripFuelTest.
final class TripFuelTests: XCTestCase {
    private func raw(_ km: Double, _ consumption: Double) throws -> JSONObject {
        try JSONObject(#"{"id":"t\#(km)-\#(consumption)","distance":\#(km),"energyConsumptions":[{"type":"Fuel","consumption":\#(consumption),"avgConsumption":\#(consumption / km * 100)}]}"#)
    }

    // Fuel figures in units of 4 ml.
    private func fourMl() throws -> [JSONObject] {
        try [raw(11.3, 140.816), raw(10.8, 256.912), raw(33.3, 623.216), raw(91.8, 980.848),
             raw(2.2, 83.856), raw(1.3, 59.760), raw(0.8, 63.568), raw(0.1, 10.4)]
    }

    func testOneScaleForAllTripsOfTheCar() throws {
        let list = try fourMl()
        XCTAssertEqual(Trip.fuelScale(list), 0.004)
        let trips = list.map { Trip.parse($0, fuelScale: 0.004) }
        // Guessed trip by trip, these two would be read in different units.
        XCTAssertEqual(trips[0].avgLPer100!, 4.98, accuracy: 0.01)
        XCTAssertEqual(trips[4].avgLPer100!, 15.25, accuracy: 0.01)
        XCTAssertEqual(trips[0].liters!, 0.563264, accuracy: 1e-9)
        // Too short for a distance-based figure: the car's own average, in the same unit.
        XCTAssertEqual(trips[7].avgLPer100!, 41.6, accuracy: 1e-9)
    }

    func testLitresAndCentilitresStillRead() throws {
        XCTAssertEqual(Trip.fuelScale(try [raw(20, 1.2), raw(15, 0.9)]), 1.0)
        let centilitres = try [raw(20, 120), raw(15, 95)]
        XCTAssertEqual(Trip.fuelScale(centilitres), 0.01)
        XCTAssertEqual(Trip.parse(centilitres[1], fuelScale: 0.01).avgLPer100!, 6.33, accuracy: 0.01)
    }

    func testTooLittleDrivingFallsBackToThePerTripGuess() throws {
        let few = try [raw(12, 0.8)]
        XCTAssertNil(Trip.fuelScale(few))
        XCTAssertEqual(Trip.parse(few[0]).liters!, 0.8, accuracy: 0)
    }
}

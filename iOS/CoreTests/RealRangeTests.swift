import XCTest
@testable import LionFlowCore

final class RealRangeTests: XCTestCase {
    private let now: Int64 = 1_800_000_000_000
    private let day: Int64 = 86_400_000
    private func trip(_ daysAgo: Int64, _ km: Double, _ kwh: Double?) -> Trip {
        Trip(id: "t\(daysAgo)-\(km)", startMillis: now - daysAgo * day, endMillis: now - daysAgo * day + 3_600_000,
             distanceKm: km, durationSec: 3600, kwh: kwh, avgKwhPer100: nil, avgSpeedKmh: nil)
    }

    func testUsesTheOwnConsumption() {
        let e = RealRange.estimate([trip(1, 60, 12), trip(2, 40, 8)], batteryPct: 80, energyType: "Electric", usableKwh: 50, now: now)
        XCTAssertEqual(e?.kwhPer100 ?? 0, 20, accuracy: 0.001)
        XCTAssertEqual(e?.km ?? 0, 200, accuracy: 0.001)
    }

    func testTripsWithoutEnergyAreLeftOut() {
        let e = RealRange.estimate([trip(1, 100, 15), trip(1, 300, nil)], batteryPct: 100, energyType: "Electric", usableKwh: 45, now: now)
        XCTAssertEqual(e?.kwhPer100 ?? 0, 15, accuracy: 0.001)
        XCTAssertEqual(e?.km ?? 0, 300, accuracy: 0.001)
    }

    func testOlderTripsWhenTheLastMonthIsShort() {
        let e = RealRange.estimate([trip(2, 20, 5), trip(60, 80, 16)], batteryPct: 50, energyType: "Electric", usableKwh: 50, now: now)
        XCTAssertEqual(e?.kwhPer100 ?? 0, 21, accuracy: 0.001)
    }

    func testShortTripsAreLeftOut() {
        let short = (1...10).map { trip(1, 2.0 + Double($0) * 0.001, 0.8) }
        let e = RealRange.estimate([trip(1, 60, 10.8), trip(2, 40, 7.2)] + short, batteryPct: 100, energyType: "Electric", usableKwh: 50, now: now)
        XCTAssertEqual(e?.kwhPer100 ?? 0, 18, accuracy: 0.001)
    }

    func testNothingWithoutEnoughDrivingOrForHybrids() {
        XCTAssertNil(RealRange.estimate([trip(1, 30, 6)], batteryPct: 80, energyType: "Electric", usableKwh: 50, now: now))
        XCTAssertNil(RealRange.estimate([trip(1, 100, 20)], batteryPct: 80, energyType: "Hybrid", usableKwh: 12, now: now))
        XCTAssertNil(RealRange.estimate([trip(1, 100, 20)], batteryPct: nil, energyType: "Electric", usableKwh: 50, now: now))
    }
}

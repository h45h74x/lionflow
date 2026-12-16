import Foundation

/// Range from the owner's own driving: the battery's level now at the consumption of the trips that have their
/// energy, the last 30 days (or all of them when the last 30 days hold less than 50 km). Short trips (under 5 km)
/// are left out when there are enough longer ones: a cold start and a warm-up use a lot for few kilometres, which
/// says little about how far a full battery goes. The car's own figure is often far too high, as it assumes mild
/// weather and gentle driving.
enum RealRange {
    struct Estimate: Equatable {
        let km: Double
        let kwhPer100: Double
    }

    private static let day: Int64 = 86_400_000
    /// Trips shorter than this are left out (see above).
    static let shortKm = 5.0

    /// `energyType` as the car reports it: only fully electric cars, as a hybrid's trips also burn fuel.
    static func estimate(_ trips: [Trip], batteryPct: Double?, energyType: String, usableKwh: Double, now: Int64 = nowMillis()) -> Estimate? {
        guard energyType == "Electric", let pct = batteryPct, pct > 0, usableKwh > 0 else { return nil }
        let all = trips.filter { ($0.kwh ?? 0) > 0 && $0.distanceKm > 0 }
        let longer = all.filter { $0.distanceKm >= shortKm }
        let withEnergy = longer.reduce(0.0) { $0 + $1.distanceKm } >= 50 ? longer : all
        let recent = withEnergy.filter { ($0.startMillis ?? 0) >= now - 30 * day }
        let used = recent.reduce(0.0) { $0 + $1.distanceKm } >= 50 ? recent : withEnergy
        let km = used.reduce(0.0) { $0 + $1.distanceKm }
        let kwh = used.reduce(0.0) { $0 + ($1.kwh ?? 0) }
        guard km >= 50, kwh > 0 else { return nil }
        let per100 = kwh / km * 100
        guard per100 >= 8, per100 <= 45 else { return nil }
        return Estimate(km: pct / 100.0 * usableKwh / per100 * 100, kwhPer100: per100)
    }
}

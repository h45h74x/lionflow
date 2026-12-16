package no.lionflow.app.model

/**
 * Range from the owner's own driving: the battery's level now at the consumption of the trips that have their
 * energy, the last 30 days (or all of them when the last 30 days hold less than 50 km). Short trips (under 5 km)
 * are left out when there are enough longer ones: a cold start and a warm-up use a lot for few kilometres, which
 * says little about how far a full battery goes. The car's own figure is often far too high, as it assumes mild
 * weather and gentle driving.
 */
object RealRange {
    data class Estimate(val km: Double, val kwhPer100: Double)

    private const val DAY = 86_400_000L
    /** Trips shorter than this are left out (see above). */
    const val SHORT_KM = 5.0

    /** [energyType] as the car reports it: only fully electric cars, as a hybrid's trips also burn fuel. */
    fun estimate(trips: List<Trip>, batteryPct: Double?, energyType: String, usableKwh: Double, now: Long = System.currentTimeMillis()): Estimate? {
        if (energyType != "Electric") return null
        val pct = batteryPct?.takeIf { it > 0 } ?: return null
        if (usableKwh <= 0) return null
        val all = trips.filter { (it.kwh ?: 0.0) > 0 && it.distanceKm > 0 }
        val longer = all.filter { it.distanceKm >= SHORT_KM }
        val withEnergy = if (longer.sumOf { it.distanceKm } >= 50) longer else all
        val recent = withEnergy.filter { (it.startMillis ?: 0L) >= now - 30 * DAY }
        val used = if (recent.sumOf { it.distanceKm } >= 50) recent else withEnergy
        val km = used.sumOf { it.distanceKm }
        val kwh = used.sumOf { it.kwh ?: 0.0 }
        if (km < 50 || kwh <= 0) return null
        val per100 = kwh / km * 100
        if (per100 !in 8.0..45.0) return null
        return Estimate(pct / 100.0 * usableKwh / per100 * 100, per100)
    }
}

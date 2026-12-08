package no.lionflow.app.bluetooth

enum class BtFeature { Trips, OdometerFuel, ParkedPosition, ServiceDue, CarAlerts }

enum class BtEnergy(val motorization: String) {
    Petrol("thermal"), Diesel("thermal"), Electric("electric"), Hybrid("hybrid")
}

data class BtCar(
    val vin: String, val name: String, val energy: BtEnergy, val deviceAddress: String,
    val features: Set<BtFeature>, val customerId: String?, val profileId: String,
    val brand: String, val country: String,
)

data class BtSnapshot(val statusJson: String?, val tripsJson: String?, val syncedAtMillis: Long?)

package no.lionflow.app.bluetooth

enum class Connection { Online, Bluetooth }

data class AddCarState(
    val connection: Connection = Connection.Online,
    val vin: String = "",
    val energy: BtEnergy = BtEnergy.Petrol,
    val deviceAddress: String? = null,
    val features: Set<BtFeature> = BtFeature.values().toSet() - BtFeature.CarAlerts,
    val name: String = "",
)

object AddCarModel {
    private val VIN = Regex("[A-HJ-NPR-Z0-9]{17}")

    fun vinValid(vin: String): Boolean = VIN.matches(vin.uppercase())

    // A car saved without a customer ID would be locked for good, so it is refused here.
    fun canSave(s: AddCarState, signedIn: Boolean, customerId: String?): Boolean =
        s.connection == Connection.Bluetooth && vinValid(s.vin) && s.deviceAddress != null &&
            signedIn && customerId != null

    fun toCar(s: AddCarState, customerId: String?, profileId: String, brand: String, country: String): BtCar =
        BtCar(
            vin = s.vin.uppercase(), name = s.name.ifBlank { brand }, energy = s.energy,
            deviceAddress = s.deviceAddress.orEmpty(), features = s.features, customerId = customerId,
            profileId = profileId, brand = brand, country = country,
        )

    fun featureOptions(energy: BtEnergy): List<BtFeature> = BtFeature.values().toList()
}

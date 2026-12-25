package no.lionflow.app.bluetooth

enum class Connection { Online, Bluetooth }

data class AddCarState(
    val connection: Connection = Connection.Online,
    val vin: String = "",
    val energy: BtEnergy = BtEnergy.Petrol,
    val deviceAddress: String? = null,
    val features: Set<BtFeature> = BtFeature.values().toSet() - BtFeature.CarAlerts,
    val name: String = "",
    /** The picked MyPeugeot export. */
    val file: ImportFile? = null,
    val reading: Boolean = false,
    val saving: Boolean = false,
    /** The VIN is the file's, not typed: the next file replaces it. */
    val vinFromFile: Boolean = false,
    /** The car was saved, but its import did not finish. */
    val failed: Boolean = false,
) {
    /** Reading or importing: nothing else is started then. */
    val busy: Boolean get() = reading || saving
    /** The car exists from the start of the import on, so its VIN stays. */
    val vinLocked: Boolean get() = saving || failed
    /** Save imports the same car's file again. */
    val retry: Boolean get() = failed && file != null && AddCarModel.otherCar(this) == null
}

object AddCarModel {
    private val VIN = Regex("[A-HJ-NPR-Z0-9]{17}")

    fun vinValid(vin: String): Boolean = VIN.matches(vin.uppercase())

    const val ONLINE_CAR = "This car is already in LionFlow with connected services. To import its trips, use Import driving data in Settings."

    /** Whether [vin] is that of one of the [online] cars: such a car is not added again over Bluetooth. */
    fun onlineCar(vin: String, online: () -> List<String>): Boolean = vinValid(vin) && online().any { it.equals(vin, true) }

    // A car saved without a customer ID would be locked for good, so it is refused here.
    fun canSave(s: AddCarState, signedIn: Boolean, customerId: String?, online: () -> List<String> = { emptyList() }): Boolean =
        !s.busy && s.connection == Connection.Bluetooth && vinValid(s.vin) && s.deviceAddress != null &&
            signedIn && customerId != null && !onlineCar(s.vin, online)

    fun toCar(s: AddCarState, customerId: String?, profileId: String, brand: String, country: String): BtCar =
        BtCar(
            vin = s.vin.uppercase(), name = s.name.ifBlank { brand }, energy = s.energy,
            deviceAddress = s.deviceAddress.orEmpty(), features = s.features, customerId = customerId,
            profileId = profileId, brand = brand, country = country,
        )

    /** An entry made on the screen. */
    fun typed(old: AddCarState, new: AddCarState): AddCarState = when {
        new.vin == old.vin -> new
        old.vinLocked -> new.copy(vin = old.vin)
        else -> new.copy(vinFromFile = false)
    }

    /** [file] is a MyPeugeot export. It fills the VIN with its first car's, unless one was typed. */
    fun picked(s: AddCarState, file: ImportFile): AddCarState {
        val next = s.copy(file = file, reading = false)
        return if (s.vinLocked || s.vin.isNotBlank() && !s.vinFromFile) next
        else next.copy(vin = file.cars.first().vin.uppercase().take(17), vinFromFile = true)
    }

    /** A picked file that can't be used: the one before goes too, with the VIN it filled, so Save can't import it. */
    fun unpicked(s: AddCarState): AddCarState {
        val next = s.copy(file = null, reading = false, vinFromFile = false)
        return if (s.vinFromFile && !s.vinLocked) next.copy(vin = "") else next
    }

    /** The VIN in the picked file when none of its cars is the one typed, else null. */
    fun otherCar(s: AddCarState): String? {
        val cars = s.file?.cars ?: return null
        val vin = s.vin.trim()
        if (!vinValid(vin) || cars.any { it.vin.equals(vin, true) }) return null
        return cars.firstOrNull()?.vin?.uppercase()
    }

    fun featureOptions(energy: BtEnergy): List<BtFeature> = BtFeature.values().toList()
}

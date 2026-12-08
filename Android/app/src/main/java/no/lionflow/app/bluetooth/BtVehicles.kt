package no.lionflow.app.bluetooth

import no.lionflow.app.api.Vehicle

/** Pure list logic for Bluetooth cars; the hooks in the view model call these. */
object BtVehicles {
    fun toVehicle(car: BtCar) = Vehicle(
        id = "bt:${car.vin}", vin = car.vin, motorization = car.energy.motorization, brand = car.brand,
        pictureUrl = null, maintenanceHref = null, modelLabel = car.name,
    )

    fun merge(server: List<Vehicle>, bluetooth: List<BtCar>): List<Vehicle> {
        val byVin = bluetooth.associateBy { it.vin }
        // Same VIN = one car, and the Bluetooth setting wins; it keeps the server car's list position.
        val serverVins = server.map { it.vin }.toSet()
        return server.map { v -> byVin[v.vin]?.let(::toVehicle) ?: v } +
            bluetooth.filter { it.vin !in serverVins }.map(::toVehicle)
    }

    fun excludeBluetooth(server: List<Vehicle>, isBluetooth: (String) -> Boolean) =
        server.filter { !isBluetooth(it.vin) }

    fun pick(list: List<Vehicle>, selectedVin: String?, isBluetooth: (String) -> Boolean): Vehicle? =
        if (selectedVin != null && isBluetooth(selectedVin)) null
        else list.firstOrNull { it.vin == selectedVin } ?: list.firstOrNull()
}

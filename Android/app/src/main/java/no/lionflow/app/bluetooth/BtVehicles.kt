package no.lionflow.app.bluetooth

import no.lionflow.app.api.Vehicle

/** Pure list logic for Bluetooth cars; the hooks in the view model call these. */
object BtVehicles {
    fun toVehicle(car: BtCar) = Vehicle(
        id = "bt:${car.vin}", vin = car.vin, motorization = car.energy.motorization, brand = car.brand,
        pictureUrl = null, maintenanceHref = null, modelLabel = car.name,
    )

    /** A same-VIN car stays the server Vehicle (id, name, photo); Bluetooth-ness comes from CarSources, not the id. */
    fun merge(server: List<Vehicle>, bluetooth: List<BtCar>): List<Vehicle> {
        val serverVins = server.map { it.vin }.toSet()
        return server + bluetooth.distinctBy { it.vin }.filter { it.vin !in serverVins }.map(::toVehicle)
    }

    /** The list to show: the raw server list plus the Bluetooth cars visible to this account. */
    fun shown(server: List<Vehicle>, store: BtCarStore, customerId: String?, signedIn: Boolean) =
        merge(server, store.visibleFor(customerId, signedIn))

    /** The car to open: the server pick, or the selected Bluetooth car from the merged list (the pick is null for those). */
    fun current(merged: List<Vehicle>, selectedVin: String?, picked: Vehicle?): Vehicle? =
        picked ?: merged.firstOrNull { it.vin == selectedVin }

    fun excludeBluetooth(server: List<Vehicle>, isBluetooth: (String) -> Boolean) =
        server.filter { !isBluetooth(it.vin) }

    fun pick(list: List<Vehicle>, selectedVin: String?, isBluetooth: (String) -> Boolean): Vehicle? =
        if (selectedVin != null && isBluetooth(selectedVin)) null
        else list.firstOrNull { it.vin == selectedVin } ?: list.firstOrNull()
}

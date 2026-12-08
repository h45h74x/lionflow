package no.lionflow.app.bluetooth

import no.lionflow.app.ui.Tab

/** What a Bluetooth car shows: tabs and fuel follow the car's energy and its switched-on features. No remote commands. */
object BtCaps {
    fun tabAllowed(tab: Tab, car: BtCar): Boolean = when (tab) {
        Tab.Home, Tab.Settings -> true
        Tab.Charging -> car.energy == BtEnergy.Electric || car.energy == BtEnergy.Hybrid
        Tab.Map -> BtFeature.ParkedPosition in car.features
        Tab.Climate -> false
        Tab.Service -> BtFeature.ServiceDue in car.features
        Tab.Trips, Tab.Reports -> BtFeature.Trips in car.features
    }

    fun fuelAllowed(car: BtCar): Boolean = BtFeature.OdometerFuel in car.features
}

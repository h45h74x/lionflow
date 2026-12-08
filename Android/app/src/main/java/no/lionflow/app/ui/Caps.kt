package no.lionflow.app.ui

import no.lionflow.app.bluetooth.BtCaps
import no.lionflow.app.bluetooth.CarSources
import no.lionflow.app.model.VehicleStatus

/** What the current car can do, so screens can hide what doesn't apply. Unknown (no status yet) = show. */
object Caps {
    fun battery(st: VehicleStatus?) = st == null || st.energyType != "Fuel"
    fun fuel(st: VehicleStatus?): Boolean {
        CarSources.selected()?.let { return BtCaps.fuelAllowed(it.car) && st != null && st.energyType != "Electric" }
        return st != null && st.energyType != "Electric"
    }
    fun position(st: VehicleStatus?) = st?.lat != null && st.lon != null
    fun climate(st: VehicleStatus?) = CarSources.selected() == null && (st == null || st.raw.has("preconditioning") || st.raw.has("airConditioning") || st.energyType != "Fuel")
    fun lockState(st: VehicleStatus?) = CarSources.selected() == null && (st == null || st.locked != null)

    fun tab(tab: Tab, st: VehicleStatus?): Boolean {
        CarSources.selected()?.let { return BtCaps.tabAllowed(tab, it.car) }
        return when (tab) {
        Tab.Charging -> battery(st)
        Tab.Map -> battery(st) || position(st)
        Tab.Climate -> climate(st)
        else -> true
        }
    }
}

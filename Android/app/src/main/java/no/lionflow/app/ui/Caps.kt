package no.lionflow.app.ui

import no.lionflow.app.model.VehicleStatus

/** A car that limits the app to what it can do itself: it has no remote commands. */
interface CarLimits {
    val fuel: Boolean
    fun tab(tab: Tab): Boolean
}

/** What the current car can do, so screens can hide what doesn't apply. Unknown (no status yet) = show. */
object Caps {
    /** The selected car's limits, null for an online car. The Bluetooth side plugs in here. */
    var limits: () -> CarLimits? = { null }
    fun battery(st: VehicleStatus?) = st == null || st.energyType != "Fuel"
    fun fuel(st: VehicleStatus?): Boolean {
        limits()?.let { return it.fuel && st != null && st.energyType != "Electric" }
        return st != null && st.energyType != "Electric"
    }
    fun position(st: VehicleStatus?) = st?.lat != null && st.lon != null
    fun climate(st: VehicleStatus?) = limits() == null && (st == null || st.raw.has("preconditioning") || st.raw.has("airConditioning") || st.energyType != "Fuel")
    fun lockState(st: VehicleStatus?) = limits() == null && (st == null || st.locked != null)

    fun tab(tab: Tab, st: VehicleStatus?): Boolean {
        limits()?.let { return it.tab(tab) }
        return when (tab) {
        Tab.Charging -> battery(st)
        Tab.Map -> battery(st) || position(st)
        Tab.Climate -> climate(st)
        else -> true
        }
    }
}

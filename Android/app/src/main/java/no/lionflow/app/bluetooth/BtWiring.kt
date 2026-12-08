package no.lionflow.app.bluetooth

import no.lionflow.app.LionFlowApp

object BtWiring {
    fun init(app: LionFlowApp) {
        CarSources.init(
            BtCarStore(SecureBtStorage(app)),
            { app.api.selectedVin }, { app.api.customerId }, { app.api.isSignedIn },
            { car -> app.api.blankStatus(BtVehicles.toVehicle(car)) },
        )
        // TODO(Task 11): schedule KeepAlive here once it exists.
    }
}

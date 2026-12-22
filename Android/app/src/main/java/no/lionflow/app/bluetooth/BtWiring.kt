package no.lionflow.app.bluetooth

import no.lionflow.app.LionFlowApp
import no.lionflow.app.api.AuthExpiredException
import no.lionflow.app.api.StellantisApi

object BtWiring {
    fun init(app: LionFlowApp) {
        CeaLog.sink = { app.remote.addLog(it) }
        CarSources.init(
            BtCarStore(SecureBtStorage(app)),
            { app.api.selectedVin }, { app.api.customerId }, { app.api.isSignedIn },
            { car -> app.api.blankStatus(BtVehicles.toVehicle(car)) },
        )
    }

    /** The car's customer is signed in, whichever account is active now (a new sign-in can have a new profile id). */
    fun profileFor(api: StellantisApi, car: BtCar) = api.signedInProfile(car.customerId, car.profileId)
    fun owns(api: StellantisApi, car: BtCar) = profileFor(api, car) != null

    fun tokens(app: LionFlowApp) = CeaTokens(
        CarSources.store(),
        fetch = { car, carData ->
            val profile = profileFor(app.api, car) ?: throw java.io.IOException("signed out")
            app.api.ceaToken(profile, car.brand, car.country, carData)
        },
        eligible = { owns(app.api, it) },
        onError = { car, e ->
            BtSession.problem(car.vin, CeaService.problemText(e))
            if (e is AuthExpiredException) KeepAlive.askToSignIn(app, car)
        },
    )
}

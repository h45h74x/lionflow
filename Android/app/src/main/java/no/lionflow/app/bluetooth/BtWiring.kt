package no.lionflow.app.bluetooth

import no.lionflow.app.LionFlowApp
import no.lionflow.app.api.AuthExpiredException
import no.lionflow.app.api.StellantisApi
import org.json.JSONObject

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

    /** Stores a trip the car sent, unless the car was removed or signed out. Nothing about the trip is logged. */
    fun saveTrip(api: StellantisApi, car: BtCar, trip: JSONObject) {
        val t = CeaTrip.from(trip) ?: return CeaLog.add("trip from the car: not usable")
        CarSources.store().markSeen(car.vin, System.currentTimeMillis())
        val added = CarSources.store().mergeIf(car.vin, listOf(t.trip), t.status, t.statusAt) { owns(api, car) }
            ?: return CeaLog.add("trip from the car: nothing new to store").also { BtSession.dataChanged(car.vin) }
        BtSession.imported(car.vin.uppercase(), added)
        BtSession.dataChanged(car.vin)
        CeaLog.add("trip from the car stored, new trips: ${added.size}")
    }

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

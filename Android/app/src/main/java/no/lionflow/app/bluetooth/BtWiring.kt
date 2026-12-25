package no.lionflow.app.bluetooth

import no.lionflow.app.LionFlowApp
import no.lionflow.app.api.AuthExpiredException
import no.lionflow.app.api.StellantisApi
import org.json.JSONObject

object BtWiring {
    /** The stored imports (settings.importedTripsJson). */
    private var imports: () -> String = { "[]" }
    private var importsOnDisk: () -> Boolean = { false }

    fun init(app: LionFlowApp) {
        imports = { app.settings.importedTripsJson }
        importsOnDisk = { app.settings.flush() }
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

    /**
     * Stores a trip the car sent, unless the car was removed or signed out. Nothing about the trip is logged.
     * False: the car must keep the trip. True: it is stored, here or among the imports, or it is not usable and only
     * the raw backup holds it.
     */
    fun saveTrip(api: StellantisApi, car: BtCar, trip: JSONObject): Boolean {
        val t = CeaTrip.from(trip) ?: run {
            CeaLog.add("trip from the car: not usable")
            return CarSources.store().get(car.vin) != null && owns(api, car)
        }
        CarSources.store().markSeen(car.vin, System.currentTimeMillis())
        // mergeIf also returns null for a trip that is already stored, so record whether it was allowed.
        var allowed = false
        // A drive that an export brought first stays there; the car's status after it is still news.
        val id = t.trip.getString("id")
        var fromImport = false
        // One step against an import, which looks here before it stores a drive.
        val added = synchronized(CarSources.store()) {
            val stored = CarSources.store().snapshot(car.vin)?.tripsJson?.contains("\"$id\"") == true
            fromImport = !stored && SameDrive.imported(imports(), car.vin, t.trip)
            val new = if (fromImport) emptyList() else listOf(t.trip)
            CarSources.store().mergeIf(car.vin, new, t.status, t.statusAt) { owns(api, car).also { allowed = it } }
        }
        if (added == null) {
            CeaLog.add(if (allowed) "trip from the car: nothing new to store" else "trip from the car: car removed or signed out")
        } else {
            BtSession.imported(car.vin.uppercase(), added)
            CeaLog.add("trip from the car stored, new trips: ${added.size}")
        }
        BtSession.dataChanged(car.vin)
        // Only the import holds this drive: the car may forget it once the import is on disk.
        if (allowed && fromImport && !importsOnDisk()) {
            CeaLog.add("trip from the car: the import that holds it is not saved yet")
            return false
        }
        return allowed
    }

    /** The raw copy, only while the car exists: removing it deletes the copies, and none may follow. Throws otherwise. */
    fun backupTrip(backup: TripBackup, vin: String, trip: JSONObject) = synchronized(CarSources.store()) {
        check(CarSources.store().get(vin) != null) { "car removed" }
        backup.save(vin, trip)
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

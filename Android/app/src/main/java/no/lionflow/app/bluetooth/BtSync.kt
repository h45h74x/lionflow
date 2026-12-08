package no.lionflow.app.bluetooth

interface BtSync {
    /** Reads the car over Bluetooth and writes ONLY into [store]: status in the Stellantis status JSON (parseStatus reads it unchanged), trips in the server trip JSON (api.parseTrips). */
    suspend fun sync(car: BtCar, store: BtCarStore): Boolean   // true = new data stored
}

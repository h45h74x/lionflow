package no.lionflow.app.bluetooth

object BtRemoval {
    /** Deletes the car and its snapshot, then calls [clearPerVin] once for the name, photo and trip tags. An unknown VIN does nothing. */
    fun remove(store: BtCarStore, vin: String, clearPerVin: (String) -> Unit) {
        if (store.get(vin) == null) return
        store.remove(vin)
        clearPerVin(vin)
    }
}

package no.lionflow.app.bluetooth

object BtRemoval {
    /** Deletes the car and its snapshot, then calls [clearPerVin] once for the name, photo and trip tags. */
    fun remove(store: BtCarStore, vin: String, clearPerVin: (String) -> Unit) {
        store.remove(vin)
        clearPerVin(vin)
    }
}

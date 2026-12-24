package no.lionflow.app.model

/** The list of shown trips, built the same way for online and Bluetooth cars. */
object TripList {
    /**
     * [own] trips of the car [vin] plus its imports, one copy per drive, the drives logged from the car that neither
     * has, with the user's edits, newest first. [bluetoothVins] are the Bluetooth cars on this phone: an import
     * marked as one of theirs shows on that car only, and a Bluetooth car shows no other car's import.
     */
    fun shown(
        own: List<Trip>, imports: List<Trip>, carTrips: List<Trip>, vin: String,
        bluetooth: Boolean, bluetoothVins: List<String>, edits: TripEdits, tags: TagData,
    ): List<Trip> {
        fun last6(v: String) = v.takeLast(6).lowercase()
        val others = bluetoothVins.map(::last6)
        val mine = imports.filter { t -> val car = importCar(t.id).lowercase(); car.isEmpty() || car == last6(vin) || (!bluetooth && car !in others) }
        val list = TripImport.oneCopyPerDrive(own + mine, vin, edits, tags)
        return edits.apply(list + notIn(list, carTrips)).sortedByDescending { it.startMillis ?: 0L }
    }

    /** The car an imported id names ("myp-<last 6 of VIN>-<id>"), or "" when it names none. */
    private fun importCar(id: String) =
        if (id.startsWith("myp-") && !TripImport.fromSnapshot(id)) id.removePrefix("myp-").substringBefore('-') else ""

    private fun notIn(list: List<Trip>, carTrips: List<Trip>): List<Trip> {
        val slack = 20 * 60_000L
        return carTrips.filter { o ->
            val a = o.startMillis ?: return@filter false; val b = o.endMillis ?: a
            list.none { t -> val ta = t.startMillis ?: return@none false; val tb = t.endMillis ?: ta; ta <= b + slack && tb >= a - slack }
        }
    }
}

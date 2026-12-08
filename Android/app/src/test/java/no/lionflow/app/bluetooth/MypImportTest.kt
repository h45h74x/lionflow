package no.lionflow.app.bluetooth

import java.io.File
import java.time.Instant
import no.lionflow.app.model.Trip
import no.lionflow.app.model.VehicleStatus
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MypImportTest {
    private val sample = File("src/test/resources/myp/sample.myp").readText()
    private val vin = "VF3SAMPLE00000000"
    private fun ms(s: String) = Instant.parse(s).toEpochMilli()
    private fun trips(v: MypVehicle) = JSONArray(v.tripsJson).let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
    private fun parsed(v: MypVehicle) = trips(v).associate { it.getString("id") to Trip.parse(it) }
    /** Edits the first vehicle's trips (by idPims) in the sample and returns the new text. */
    private fun edit(f: (Map<Int, JSONObject>) -> Unit): String {
        val a = JSONArray(sample)
        val t = a.getJSONObject(0).getJSONArray("trips")
        f((0 until t.length()).map { t.getJSONObject(it) }.associateBy { it.getInt("idPims") })
        return a.toString()
    }
    private val one get() = MypImport.parse(sample).single()

    @Test fun vinIsRead() {
        assertEquals(vin, one.vin); assertEquals(vin, MypImport.firstVin(sample))
    }

    @Test fun mergedTripCountedOnce() {
        assertEquals(3, one.tripCount)
        assertEquals(1, parsed(one).values.count { it.startMillis == ms("2024-03-06T08:00:00Z") })
    }

    @Test fun tripsRoundTripThroughParse() {
        val p = parsed(one)
        val t = p.getValue("myp-1001")
        assertEquals(10.0, t.distanceKm, 0.0)
        assertEquals(ms("2024-03-05T07:30:00Z"), t.startMillis); assertEquals(ms("2024-03-05T07:45:00Z"), t.endMillis)
        assertEquals(900.0, t.durationSec!!, 0.0)
        assertEquals(0.5, t.liters!!, 1e-9); assertEquals(5.0, t.avgLPer100!!, 1e-9)
        assertEquals(60.0, t.fuelEndPct!!, 0.0); assertNull(t.fuelStartPct)
        val m = p.getValue("myp-p3")
        assertEquals(17.5, m.distanceKm, 0.0); assertEquals(1.1, m.liters!!, 1e-9)
    }

    @Test fun statusRoundTripsThroughParse() {
        val v = one
        val s = VehicleStatus.parse(JSONObject(v.statusJson!!), null)
        assertEquals(10040.0, s.odometerKm!!, 0.0); assertEquals(60.0, s.fuelPct!!, 0.0)
        assertEquals(450.0, s.rangeKm!!, 0.0); assertEquals(450.0, s.fuelRangeKm!!, 0.0)
        assertEquals("Fuel", s.energyType); assertEquals(10.2, s.lat!!, 0.0); assertEquals(20.2, s.lon!!, 0.0)
        assertEquals(12000.0, s.kmToService!!, 0.0); assertEquals(200.0, s.daysToService!!, 0.0)
        assertEquals(v.syncMillis, s.updatedAtMillis)
    }

    @Test fun syncTimeIsNewestTripEnd() = assertEquals(ms("2024-03-06T08:30:00Z"), one.syncMillis)

    @Test fun filtersAndSentinels() {
        assertEquals(2, MypImport.parse(edit { it.getValue(1).put("distance", 0.05) }).single().tripCount)
        assertEquals(2, MypImport.parse(edit { it.getValue(2).put("travelTime", -5) }).single().tripCount)
        val v = MypImport.parse(edit { it.getValue(2).put("fuelConsumption", 0); it.getValue(3).put("fuelConsumption", 2147483600) }).single()
        val p = parsed(v)
        assertNull(p.getValue("myp-1002").liters); assertNull(p.getValue("myp-p3").liters)
        assertTrue(trips(v).none { it.has("energyConsumptions") && it.getString("id") != "myp-1001" })
        assertNull(VehicleStatus.parse(JSONObject(MypImport.parse(edit { it.getValue(3).put("daysUntilNextMaintenance", 4095) }).single().statusJson!!), null).daysToService)
        assertThrows(IllegalArgumentException::class.java) { MypImport.parse("{}") }
        assertThrows(IllegalArgumentException::class.java) { MypImport.parse("[{\"trips\":[]}]") }
        val none = MypImport.parse(edit { m -> m.values.forEach { it.put("distance", 0.0) } }).single()
        assertNull(none.statusJson); assertNull(none.syncMillis); assertEquals(0, none.tripCount)
    }

    @Test fun applyWritesSnapshotAndIsIdempotent() {
        val store = BtCarStore(MemoryBtStorage())
        val v = one
        assertEquals(3, MypImport.apply(store, v))
        val snap = store.snapshot(vin)!!
        assertEquals(v.syncMillis, snap.syncedAtMillis); assertEquals(v.statusJson, snap.statusJson)
        assertEquals(3, JSONArray(snap.tripsJson).length())
        MypImport.apply(store, v)
        assertEquals(3, JSONArray(store.snapshot(vin)!!.tripsJson).length())
        val old = MypImport.parse(sample.replace("2024-", "2020-")).single()
        MypImport.apply(store, old)
        val after = store.snapshot(vin)!!
        assertEquals(v.statusJson, after.statusJson); assertEquals(v.syncMillis, after.syncedAtMillis)
        assertEquals(3, JSONArray(after.tripsJson).length())
    }
}

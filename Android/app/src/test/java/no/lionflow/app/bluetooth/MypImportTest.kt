package no.lionflow.app.bluetooth

import java.io.File
import java.time.Instant
import no.lionflow.app.model.VehicleStatus
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MypImportTest {
    private val sample = File("src/test/resources/myp/sample.myp").readText()
    private val vin = "VF3SAMPLE00000000"
    private fun ms(s: String) = Instant.parse(s).toEpochMilli()
    private fun parsed(v: MypVehicle) = v.trips.associate { it.json.getString("id") to it.json }
    /** Edits the first vehicle's trips (by idPims) in the sample and returns the new text. */
    private fun edit(f: (Map<Int, JSONObject>) -> Unit): String {
        val a = JSONArray(sample)
        val t = a.getJSONObject(0).getJSONArray("trips")
        f((0 until t.length()).map { t.getJSONObject(it) }.associateBy { it.getInt("idPims") })
        return a.toString()
    }
    private val one get() = MypImport.parse(sample).single()

    @Test fun vinIsRead() = assertEquals(vin, one.vin)

    @Test fun mergedTripCountedOnce() {
        assertEquals(3, one.trips.size)
        assertEquals(1, one.trips.count { it.json.getLong("start") == ms("2024-03-06T08:00:00Z") })
    }

    @Test fun tripsComeFromTheSharedImport() {
        val t = parsed(one).getValue("myp-000000-1001")
        assertEquals(10.0, t.getDouble("km"), 0.0)
        assertEquals(ms("2024-03-05T07:30:00Z"), t.getLong("start")); assertEquals(ms("2024-03-05T07:45:00Z"), t.getLong("end"))
        assertEquals(0.5, t.getDouble("liters"), 1e-9)
    }

    @Test fun eachCarHasItsOwnTripsAlsoWhenTwoLookAlike() {
        // Two cars, a minute apart, one trip with energy and one without: within one car that is one drive.
        fun car(v: String, id: Int, at: String, energy: String) =
            """{"vin":"$v","trips":[{"id":$id,"start":{"date":"2024-01-01T$at:00.000Z"},"end":{"date":"2024-01-01T09:00:00.000Z"},"distance":10$energy}]}"""
        val cars = MypImport.parse("[" + car(vin, 1, "08:00", "") + "," + car("VF3OTHER000000001", 2, "08:01", ",\"electricConsumption\":2") + "]")
        assertEquals(listOf("myp-000000-1", "myp-000001-2"), cars.flatMap { c -> c.trips.map { it.json.getString("id") } })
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

    @Test fun statusSkipsTripsThatWereNotDriven() {
        fun at(change: (JSONObject) -> Unit) = MypImport.parse(edit { change(it.getValue(3)) }).single().syncMillis
        val second = ms("2024-03-05T16:20:00Z")
        assertEquals(second, at { it.put("distance", 0.05) })
        assertEquals(second, at { it.put("travelTime", -5) })
        assertNull(VehicleStatus.parse(JSONObject(MypImport.parse(edit { it.getValue(3).put("daysUntilNextMaintenance", 4095) }).single().statusJson!!), null).daysToService)
        assertThrows(IllegalArgumentException::class.java) { MypImport.parse("{}") }
        assertThrows(IllegalArgumentException::class.java) { MypImport.parse("[{\"trips\":[]}]") }
        val none = MypImport.parse(edit { m -> m.values.forEach { it.put("distance", 0.0) } }).single()
        assertNull(none.statusJson); assertNull(none.syncMillis)
    }
}

package no.lionflow.app.bluetooth

import java.time.Instant
import java.time.ZoneId
import no.lionflow.app.model.Trip
import no.lionflow.app.model.VehicleStatus
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CeaTripTest {
    private val zone = ZoneId.of("Europe/Oslo")
    private val now = Instant.parse("2026-12-01T00:00:00Z")
    private fun ms(s: String) = Instant.parse(s).toEpochMilli()
    private fun convert(t: JSONObject) = CeaTrip.from(t, zone, now)!!
    private fun status(c: CeaTrip) = VehicleStatus.parse(JSONObject(c.status!!), null)
    private fun with(key: String, value: Any?) = FakeCar.trip().put(key, value)

    @Test fun tripAndStatusReadBackThroughTheAppsParsers() {
        val c = convert(FakeCar.trip())
        val t = Trip.parse(c.trip)
        assertEquals("cea-7-${Instant.parse("2026-01-02T17:14:42Z").epochSecond}", t.id)
        // Winter: Oslo is one hour ahead of the false Z.
        assertEquals(ms("2026-01-02T16:14:42Z"), t.startMillis); assertEquals(ms("2026-01-02T16:24:42Z"), t.endMillis)
        assertEquals(3.3, t.distanceKm, 1e-9); assertEquals(600.0, t.durationSec!!, 0.0)
        assertEquals(0.3, t.liters!!, 1e-9); assertEquals(55.0, t.fuelEndPct!!, 0.0); assertNull(t.fuelStartPct)
        assertEquals(t.endMillis, c.statusAt!!)
        val s = status(c)
        assertEquals(12343.3, s.odometerKm!!, 0.0); assertEquals(55.0, s.fuelPct!!, 0.0); assertEquals(420.0, s.fuelRangeKm!!, 0.0)
        assertEquals("Fuel", s.energyType)
        assertEquals(59.1234, s.lat!!, 0.0); assertEquals(10.1234, s.lon!!, 0.0)
        assertEquals(9000.0, s.kmToService!!, 0.0); assertEquals(200.0, s.daysToService!!, 0.0)
        assertEquals(c.statusAt!!, s.updatedAtMillis)
    }

    @Test fun summerTime() {
        val c = convert(FakeCar.trip(start = "2026-07-02T17:00:00.000Z", end = "2026-07-02T17:30:00.000Z"))
        assertEquals(ms("2026-07-02T15:00:00Z"), Trip.parse(c.trip).startMillis)
        assertEquals("raw time in the id", "cea-7-${Instant.parse("2026-07-02T17:00:00Z").epochSecond}", c.trip.getString("id"))
    }

    @Test fun aDriveAcrossTheAutumnClockChangeIsKept() {
        // Oslo goes from 03:00 back to 02:00 on 25 October 2026: 02:10 is the second one.
        val t = Trip.parse(convert(FakeCar.trip(start = "2026-10-25T02:50:00.000Z", end = "2026-10-25T02:10:00.000Z")).trip)
        assertEquals(ms("2026-10-25T00:50:00Z"), t.startMillis)
        assertEquals(ms("2026-10-25T01:10:00Z"), t.endMillis)
    }

    @Test fun noStatusFromMoreThanADayAhead() {
        fun at(now: String) = CeaTrip.from(FakeCar.trip(), zone, Instant.parse(now))!!
        assertNotNull(at("2026-01-01T16:24:42Z").status) // the end is exactly one day ahead
        val c = at("2026-01-01T16:24:41Z")
        assertNull(c.status); assertNull(c.statusAt)
        assertEquals(3.3, Trip.parse(c.trip).distanceKm, 1e-9)
    }

    @Test fun unusableTripsGiveNothing() {
        listOf(
            JSONObject(),
            with("CEA.SmartApps.TripNumber", null), with("CEA.SmartApps.TripNumber", "x"),
            with("CEA.SmartApps.TripStart.Time", null), with("CEA.SmartApps.TripEnd.Time", "yesterday"),
            with("CEA.SmartApps.TripStart.Mileage", null), with("CEA.SmartApps.TripEnd.Mileage", "NaN"),
            with("CEA.SmartApps.TripEnd.Mileage", "12340.0"), // no distance
            FakeCar.trip(end = "2026-01-02T17:00:00.000Z"), // ends before it starts
        ).forEach { assertNull(it.toString(), CeaTrip.from(it, zone, now)) }
        assertNotNull("0.1 km counts", CeaTrip.from(with("CEA.SmartApps.TripEnd.Mileage", "12340.1"), zone, now))
    }

    @Test fun aTimeThatCanNeverBeStoredGivesNothing() {
        // No place in a time zone, then no epoch milliseconds.
        listOf("+1000000000-12-31T23:59:59Z", "-1000000000-01-01T00:00:00Z", "+300000000-01-01T00:00:00Z", "-300000000-01-01T00:00:00Z")
            .forEach { time ->
                listOf("CEA.SmartApps.TripStart.Time", "CEA.SmartApps.TripEnd.Time").forEach { key ->
                    assertNull("$key $time", CeaTrip.from(with(key, time), zone, now))
                }
                assertNull(time, CeaTrip.from(FakeCar.trip(start = time, end = time), zone, now))
            }
    }

    @Test fun badOptionalFieldsAreLeftOut() {
        val t = FakeCar.trip()
            .put("CEA.SmartApps.TripFuelConsumption", "Infinity")
            .put("CEA.VehicleData.Maintenance.FuelLevel", 255).put("CEA.VehicleData.Engine.FuelAutonomy", 65535)
            .put("CEA.VehicleData.Maintenance.DaysForNextMaintenance", 4095)
            .put("CEA.VehicleData.Maintenance.KMBeforeNextMaintenance", 16_000_000)
        val c = convert(t)
        assertNull(Trip.parse(c.trip).liters); assertNull(Trip.parse(c.trip).fuelEndPct)
        val s = status(c)
        assertNull(s.fuelPct); assertNull(s.fuelRangeKm); assertNull(s.daysToService); assertNull(s.kmToService)
        assertEquals(12343.3, s.odometerKm!!, 0.0)
    }

    @Test fun noPositionForJunk() {
        fun pos(value: String, quality: String = "ff") = status(convert(with("CEA.SmartApps.TripEnd.GPS.Current", value)
            .put("CEA.SmartApps.TripEnd.GPS.Quality", quality))).lat
        assertNull(pos("longitude_position:0,latitude_position:0"))
        assertNull(pos("longitude_position:200,latitude_position:59.1"))
        assertNull(pos("longitude_position:10.1,latitude_position:95"))
        assertNull(pos("longitude_position:NaN,latitude_position:59.1"))
        assertNull(pos("nonsense"))
        assertNull(pos("longitude_position:10.1,latitude_position:59.1", "00"))
        assertEquals(59.1, pos("longitude_position:10.1,latitude_position:59.1")!!, 0.0)
    }

    @Test fun overdueServiceIsDueNow() {
        val s = status(convert(with("CEA.VehicleData.Maintenance.MaintenanceExceed", true)))
        assertEquals(0.0, s.kmToService!!, 0.0); assertEquals(0.0, s.daysToService!!, 0.0)
    }
}

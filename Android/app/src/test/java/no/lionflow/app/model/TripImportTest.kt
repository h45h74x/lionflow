package no.lionflow.app.model

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class TripImportTest {
    private val min = 60_000L

    private fun trip(id: String, from: Long, to: Long?, km: Double = 10.0) =
        Trip(id, from * min, to?.let { it * min }, km, null, null, null, null)

    private fun left(vararg trips: Trip, vin: String = "VF3SYNTHETIC123456", edits: String = "", tags: TagData = TagData()) =
        TripImport.oneCopyPerDrive(trips.toList(), vin, TripEdits(edits), tags).map { it.id }

    @Test fun serverCopyWins() {
        assertEquals(listOf("s"), left(trip("s", 100, 120), trip("myp--a", 101, 121)))
        assertEquals(listOf("s"), left(trip("csv-a", 100, 120), trip("s", 100, 120)))
    }

    @Test fun importWithoutServerCopyStays() {
        assertEquals(listOf("s", "myp--a"), left(trip("s", 100, 120), trip("myp--a", 200, 220)))
        assertEquals(listOf("myp--a", "csv-b"), left(trip("myp--a", 100, 120), trip("csv-b", 100, 120)))
    }

    @Test fun drivesThatOnlyTouchStayApart() {
        // The next drive starts the minute the server's one ends, or a little before it in a file without seconds.
        assertEquals(listOf("s", "myp--a"), left(trip("s", 100, 110), trip("myp--a", 110, 120)))
        assertEquals(listOf("s", "csv-a"), left(trip("s", 100, 111), trip("csv-a", 110, 120)))
    }

    @Test fun onlyOfficialImportsAreDropped() {
        assertEquals(listOf("s", "t", "imp-1", "car-1"), left(trip("s", 100, 120), trip("t", 100, 120), trip("imp-1", 100, 120), trip("car-1", 100, 120)))
        assertEquals(listOf("car-1", "myp--a"), left(trip("car-1", 100, 120), trip("myp--a", 100, 120)))
    }

    @Test fun tripsWithoutTimesStay() {
        val s = trip("s", 100, 120)
        assertEquals(listOf("s", "myp--a", "myp--b", "myp--c"),
            left(s, trip("myp--a", 100, null), trip("myp--b", 100, 100), Trip("myp--c", null, 120 * min, 10.0, null, null, null, null)))
    }

    @Test fun longImportRowNeedsMostOfItsDistanceOnTheServer() {
        val row = trip("myp--a", 100, 220, 40.0)
        assertEquals(listOf("s", "t"), left(trip("s", 100, 120, 20.0), trip("t", 200, 220, 20.0), row))
        assertEquals(listOf("s", "myp--a"), left(trip("s", 100, 120, 12.0), row))
    }

    @Test fun serverTripHoldingTwoImportRows() {
        assertEquals(listOf("s"), left(trip("s", 100, 160, 30.0), trip("myp--a", 100, 120, 15.0), trip("myp--b", 140, 160, 15.0)))
    }

    @Test fun longWrongServerTripDoesNotHideLongerImports() {
        assertEquals(listOf("s", "myp--a"), left(trip("s", 0, 16_000, 2.0), trip("myp--a", 500, 560, 40.0)))
    }

    @Test fun sameIdKeepsTheFirstCopy() {
        assertEquals(listOf("myp--1"), left(trip("myp--1", 100, 120), trip("myp--1", 100, 120)))
    }

    @Test fun handTaggedAndEditedImportsStay() {
        val s = trip("s", 100, 120); val a = trip("myp--1", 100, 120)
        fun mark(tag: String, auto: Boolean) = TagData(marks = mapOf("myp--1" to TagMark(tag, auto, 10.0, null, 0)))
        assertEquals(listOf("s", "myp--1"), left(s, a, tags = mark("t1", false)))
        assertEquals(listOf("s"), left(s, a, tags = mark("t1", true)))
        assertEquals(listOf("s"), left(s, a, tags = mark("", false)))
        assertEquals(listOf("s", "myp--1"), left(s, a, edits = """{"edits":{"myp--1":{"km":11}}}"""))
    }

    @Test fun deletedServerTripDoesNotHideTheImport() {
        // The deleted trip itself stays in the list: the deletions are applied to it afterwards, as before.
        assertEquals(listOf("s", "myp--1"), left(trip("s", 100, 120), trip("myp--1", 100, 120), edits = """{"deleted":["s"]}"""))
    }

    @Test fun correctedServerTimeAndDistanceAreUsed() {
        val a = trip("myp--1", 500, 520)
        assertEquals(listOf("s"), left(trip("s", 100, 120), a, edits = """{"edits":{"s":{"start":${500 * min},"end":${520 * min}}}}"""))
        assertEquals(listOf("s", "myp--1"), left(trip("s", 500, 520), a, edits = """{"edits":{"s":{"km":2}}}"""))
    }

    @Test fun anotherCarsImportStays() {
        val s = trip("s", 100, 120)
        assertEquals(listOf("s", "myp-999999-1"), left(s, trip("myp-999999-1", 100, 120)))
        assertEquals(listOf("s"), left(s, trip("myp-123456-1", 100, 120)))
        assertEquals(listOf("s"), left(s, trip("myp-abc12x-1", 100, 120), vin = "VF3SYNTHETICABC12X"))
        assertEquals(listOf("s", "myp-123456-1"), left(s, trip("myp-123456-1", 100, 120), vin = ""))
        assertEquals(listOf("s"), left(s, trip("myp--1", 100, 120)))
        assertEquals(listOf("s"), left(s, trip("csv-1", 100, 120)))
    }

    @Test fun snapshotTripIsTheCarsOwnCopy() {
        // "myp-<id>" comes from a Bluetooth car's own list, an import of it names the car.
        assertEquals(listOf("myp-1001"), left(trip("myp-1001", 100, 120), trip("myp-123456-1001", 100, 120)))
        assertEquals(listOf("myp-p3"), left(trip("myp-p3", 100, 120), trip("csv-a", 100, 120)))
    }

    @Test fun overlappingAndUnsortedServerTrips() {
        assertEquals(listOf("late", "long", "short"),
            left(trip("late", 900, 920), trip("myp--1", 300, 320), trip("long", 100, 400, 100.0), trip("myp--2", 900, 920), trip("short", 200, 210, 4.0)))
    }

    private val plainKeys = setOf("id", "start", "end", "km", "min", "kwh", "avg", "speed")
    private val fuel = ""","fuelConsumption":500000"""

    private fun row(id: Int, extra: String = "", at: String = "08:00") =
        """{"id":$id,"start":{"date":"2020-01-02T$at:00.000Z","mileage":100},"end":{"date":"2020-01-02T09:00:00.000Z","mileage":110},"distance":10$extra}"""

    private fun parse(vararg rows: String) =
        TripImport.parse("""[{"vin":"VF3SYNTHETIC000001","trips":[${rows.joinToString(",")}]}]""").map { it.json }

    private fun keys(j: JSONObject) = j.keys().asSequence().toSet()

    @Test fun mypFuelIsReadInLitres() {
        val j = parse(row(1, fuel + ""","fuelLevel":60""")).single()
        assertEquals(plainKeys + "liters", keys(j))
        assertEquals(0.5, j.getDouble("liters"), 1e-9)
    }

    @Test fun mypWithoutFuelDataReadsAsBefore() {
        for (none in listOf("", ""","fuelConsumption":0""", ""","fuelConsumption":2147483600""", ""","fuelConsumption":-1""")) {
            assertEquals(none, plainKeys, keys(parse(row(1, none)).single()))
        }
    }

    @Test fun fuelSurvivesTheTwinMerge() {
        val j = parse(row(1), row(2, ""","electricConsumption":2""" + fuel, "08:01")).single()
        assertEquals(2.0, j.getDouble("kwh"), 0.0); assertEquals(0.5, j.getDouble("liters"), 1e-9)
    }

    @Test fun sameFuelTripListedTwiceIsOneTrip() {
        assertEquals("myp-000001-1", parse(row(1, fuel), row(2, fuel)).single().getString("id"))
        // Only an exact repeat: a minute apart may be another short drive, and rows without fuel read as before.
        assertEquals(2, parse(row(1, fuel), row(2, fuel, "08:01")).size)
        assertEquals(2, parse(row(1), row(2)).size)
    }

    @Test fun reimportFillsOnlyMissingFuel() {
        val stored = JSONObject().put("km", 10.0)
        TripImport.fillFuel(stored, JSONObject().put("km", 99.0).put("liters", 0.5))
        assertEquals(10.0, stored.getDouble("km"), 0.0); assertEquals(0.5, stored.getDouble("liters"), 0.0)
        TripImport.fillFuel(stored, JSONObject().put("liters", 0.9))
        assertEquals(0.5, stored.getDouble("liters"), 0.0)
        val bare = JSONObject()
        TripImport.fillFuel(bare, JSONObject())
        assertEquals(emptySet<String>(), keys(bare))
    }

    @Test fun fuelOfADriveOnBothSidesCountsOnce() {
        val both = listOf(trip("s", 100, 120).copy(liters = 0.5), trip("myp--1", 100, 120).copy(liters = 0.5))
        assertEquals(0.5, FuelStats.liters(TripImport.oneCopyPerDrive(both, "", TripEdits(""), TagData())), 0.0)
    }
}

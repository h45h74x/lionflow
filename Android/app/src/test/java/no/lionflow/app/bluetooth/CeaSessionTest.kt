package no.lionflow.app.bluetooth

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private val SYNC = listOf("CEA.SmartApps.activate", "CEA.SmartApps.CurrentTrip", "CEA.SmartApps.TripCount")

class CeaSessionTest {
    private val token = JSONObject().put("token", "T").put("token_signature", "S")
    private var opened = 0
    private val asked = mutableListOf<Pair<String, Boolean>>()

    private val trips = mutableListOf<JSONObject>()
    private val backups = mutableListOf<JSONObject>()
    private var onTrip: (JSONObject) -> Boolean = { trips.add(it) }
    private var backup: (JSONObject) -> Unit = { backups += it }

    @Before fun reset() = BtSession.reset()

    private fun session(car: FakeCar, give: JSONObject? = token) = CeaSession(
        car.input, car.output, car.name, "001122334455", "test.app",
        token = { data, rejected -> asked += data to rejected; give }, onOpen = { opened++ }, onTrip = { onTrip(it) }, backup = { backup(it) },
        timeoutMs = 300, keepAliveMs = 20,
    )

    private fun sent(car: FakeCar) = car.received.toList()
    private fun signals(car: FakeCar) = sent(car).map { it.getJSONObject("payload").getJSONArray("query").getJSONObject(0).keys().next() }

    @Test fun helloCarDataOpenKeepAliveAndCarCloses() = runBlocking {
        val car = FakeCar()
        session(car).run()
        assertEquals(1, opened)
        val (hello, carData, open) = sent(car)
        assertEquals("cea://TEST CAR@001122334455:0", hello.getString("dstid"))
        assertEquals("cea://test.app@020000000000:3", carData.getString("srcid"))
        assertEquals("cea://TESTUNIT@001122334455:3", carData.getString("dstid"))
        assertEquals("session.open", open.getString("sessioncmd"))
        assertEquals("2000-01-01T00:00:00.000Z".length, open.getString("timestamp").length)
        val value = open.getJSONObject("payload").getJSONArray("query").getJSONObject(0).getJSONObject("CEA.Permission.List")
        assertEquals("T", value.getString("token"))
        assertEquals("S", value.getString("token_signature"))
        assertEquals("Q0FS", JSONObject(asked.single().first).getString("CarData"))
        assertEquals("test-key", sent(car).last().getString("sessionKey"))
        assertEquals(SYNC, signals(car).subList(3, 6))
        assertTrue(trips.isEmpty())
    }

    private val number = "CEA.SmartApps.TripNumber"
    private fun numbers() = trips.map { it.getInt(number) }
    private fun keptAlive(car: FakeCar) = signals(car).last() == "CEA.Protocol.SupportedVersions"

    @Test fun syncAsksInOrderAndReadsEveryStoredTripAcknowledgingEach() = runBlocking {
        val car = FakeCar(stored = listOf(FakeCar.trip(1), FakeCar.trip(2), FakeCar.trip(3)))
        session(car).run()
        val sync = sent(car).drop(3).take(4)
        assertEquals(SYNC + "CEA.SmartApps.StoredTrip", signals(car).subList(3, 7))
        assertEquals(listOf("SET", "SUBSCRIBE", "GET", "GET"), sync.map { it.getJSONObject("payload").getString("type") })
        assertEquals(1, sync[0].getJSONObject("payload").getJSONArray("query").getJSONObject(0).getInt("CEA.SmartApps.activate"))
        val tail = "CEA.SmartApps.StoredTrip" to "CEA.SmartApps.AckTrip"
        // Per trip: read, ack, count again; the car is empty at the end.
        assertEquals(List(3) { listOf(tail.first, tail.second, "CEA.SmartApps.TripCount") }.flatten(), signals(car).drop(6).take(9))
        assertEquals(listOf(1, 2, 3), numbers())
        assertEquals(listOf(1, 2, 3), backups.map { it.getInt(number) })
        assertEquals(listOf<Any?>(1, 2, 3), car.acked.toList())
        assertTrue(keptAlive(car))
    }

    @Test fun aFailingStoreMeansNoAck() = runBlocking {
        onTrip = { error("disk full") }
        val car = FakeCar(stored = listOf(FakeCar.trip(1), FakeCar.trip(2)))
        session(car).run()
        assertEquals(1, backups.size) // the loop stops at the first trip
        assertTrue(car.acked.isEmpty())
        assertEquals(1, signals(car).count { it == "CEA.SmartApps.StoredTrip" })
        assertTrue(keptAlive(car))
    }

    @Test fun aStoreThatKeepsNothingMeansNoAck() = runBlocking {
        onTrip = { false }
        val car = FakeCar(stored = listOf(FakeCar.trip(1), FakeCar.trip(2)))
        session(car).run()
        assertEquals(1, backups.size) // the loop stops at the first trip
        assertTrue(car.acked.isEmpty())
        assertTrue(keptAlive(car))
    }

    @Test fun aFailingBackupMeansNeitherStoreNorAck() = runBlocking {
        backup = { error("no space") }
        val car = FakeCar(stored = listOf(FakeCar.trip(1)))
        session(car).run()
        assertTrue(trips.isEmpty())
        assertTrue(car.acked.isEmpty())
        assertTrue(keptAlive(car))
    }

    @Test fun aTripWithAnAbsurdDateDoesNotBlockTheNextOne() = runBlocking {
        // Like BtWiring.saveTrip: a trip that is not usable stays only in the backup and is acknowledged.
        onTrip = { if (CeaTrip.from(it) != null) trips.add(it); true }
        val absurd = "+1000000000-12-31T23:59:59Z"
        val car = FakeCar(stored = listOf(FakeCar.trip(1, absurd, absurd), FakeCar.trip(2)))
        session(car).run()
        assertEquals(listOf(2), numbers())
        assertEquals(listOf<Any?>(1, 2), car.acked.toList())
    }

    @Test fun aJsonNullTripNumberIsNotAcknowledged() = runBlocking {
        // After a good one: as the first trip, NULL.equals(null) already stops the loop.
        val car = FakeCar(stored = listOf(FakeCar.trip(1), FakeCar.trip(2).put(number, JSONObject.NULL)))
        session(car).run()
        assertEquals(listOf<Any?>(1), car.acked.toList())
    }

    @Test fun aMissedKeepAliveDoesNotEndTheSession() = runBlocking {
        val lines = java.util.Collections.synchronizedList(mutableListOf<String>())
        CeaLog.reset(); CeaLog.sink = { lines += it }
        val car = FakeCar(silentOpen = setOf("CEA.Protocol.SupportedVersions"))
        val job = launch(Dispatchers.IO) { runCatching { session(car).run() } }
        withTimeout(10_000) { while (synchronized(lines) { lines.none { "keep-alive missed" in it } }) delay(20) }
        assertTrue(job.isActive)
        car.close() // the read error is what ends a session
        withTimeout(10_000) { job.join() }
    }

    @Test fun noTripsMeansNoStoredTrip() = runBlocking {
        val car = FakeCar()
        session(car).run()
        assertTrue("CEA.SmartApps.StoredTrip" !in signals(car))
        assertTrue(keptAlive(car))
    }

    @Test fun eventsWhileIdleAreTakenAndNullIsIgnored() = runBlocking {
        val car = FakeCar(notifyAfterCount = listOf(FakeCar.trip(2), null, FakeCar.trip(3)), keepAlivesBeforeClose = 3)
        session(car).run()
        assertEquals(listOf(2, 3), numbers())
    }

    @Test fun eventsWhileARequestWaitsAreNeverTheReply() = runBlocking {
        // The one before the SUBSCRIBE reply has the same id as the request.
        val car = FakeCar(tripCount = 1, storedTrip = FakeCar.trip(1), notifyBefore = mapOf(
            "CEA.SmartApps.CurrentTrip" to listOf(FakeCar.trip(2), null),
            "CEA.SmartApps.TripCount" to listOf(FakeCar.trip(3)),
            "CEA.SmartApps.StoredTrip" to listOf(FakeCar.trip(4)),
        ))
        session(car).run()
        assertEquals(listOf(2, 3, 4, 1, 3), numbers()) // TripCount is asked again after the ack, so its event comes twice
        assertEquals(1, signals(car).count { it == "CEA.SmartApps.CurrentTrip" })
    }

    @Test fun noEventIsLostWhenItArrivesAsATimeoutFires() = runBlocking {
        val car = FakeCar(notifyAfterCount = List(3000) { FakeCar.trip(it) })
        CeaSession(car.input, car.output, car.name, "001122334455", "test.app",
            token = { _, _ -> token }, onOpen = {}, onTrip = { onTrip(it) }, backup = {}, timeoutMs = 30_000, keepAliveMs = 1).run()
        assertEquals(3000, trips.size)
    }

    @Test fun existingSubscriptionIsFine() = runBlocking {
        val lines = mutableListOf<String>()
        CeaLog.reset(); CeaLog.sink = { lines += it }
        session(FakeCar(tripCount = 1, storedTrip = FakeCar.trip(1), statuses = mapOf("CEA.SmartApps.CurrentTrip" to "409"))).run()
        assertEquals(listOf(1), numbers())
        assertTrue(lines.none { "failed" in it })
    }

    @Test fun failedStepsAndBadDataKeepTheSession() = runBlocking {
        val bad = listOf(
            FakeCar(tripCount = 1, storedTrip = FakeCar.trip(1), statuses = SYNC.associateWith { "500" }),
            FakeCar(tripCount = 1, storedTrip = FakeCar.trip(1), statuses = mapOf("CEA.SmartApps.StoredTrip" to "500")),
            FakeCar(tripCount = 1, storedTrip = "garbage"),
            FakeCar(tripCount = 1, storedTrip = null),
        )
        for (car in bad) { session(car).run(); assertTrue(keptAlive(car)) }
        assertTrue(trips.isEmpty())
    }

    @Test fun silentStoredTripThenKeepAliveStillRuns() = runBlocking {
        val car = FakeCar(tripCount = 1, silent = setOf("CEA.SmartApps.StoredTrip"))
        session(car).run()
        assertTrue(keptAlive(car))
        assertEquals(1, sent(car).filter { "StoredTrip" in it.toString() }.map { it.getString("id") }.distinct().size)
    }

    @Test fun carClosingDuringTheSyncEndsTheSessionNormally() = runBlocking {
        for (signal in SYNC + "CEA.SmartApps.StoredTrip") {
            val car = FakeCar(tripCount = 1, closeOn = signal)
            session(car).run()
            assertEquals(signal, signals(car).last())
        }
    }

    @Test fun cancellationFromTheStorePassesThrough() {
        onTrip = { throw kotlin.coroutines.cancellation.CancellationException() }
        assertThrows(kotlin.coroutines.cancellation.CancellationException::class.java) {
            runBlocking { session(FakeCar(tripCount = 1, storedTrip = FakeCar.trip(1))).run() }
        }
    }

    @Test fun noTokenMeansNoOpen() = runBlocking {
        val car = FakeCar()
        session(car, give = null).run()
        assertEquals(0, opened)
        assertEquals(2, sent(car).size)
    }

    @Test fun refusedTokenIsReplacedOnce() = runBlocking {
        session(FakeCar(acceptOpen = 2)).run()
        assertEquals(listOf(false, true), asked.map { it.second })
        assertEquals(1, opened)
    }

    @Test fun refusedTwiceGivesUp() {
        assertThrows(CeaRefused::class.java) { runBlocking { session(FakeCar(acceptOpen = 0)).run() } }
        assertEquals(0, opened)
    }

    @Test fun onlyTheChosenCarIsServed() = runBlocking {
        val stranger = FakeCar(address = "AA:AA:AA:AA:AA:AA")
        val car = BtCar("TESTVIN0000000001", "c", BtEnergy.Petrol, "00:11:22:33:44:55", emptySet(), "cust", "", "peugeot", "NO")
        CeaServer.serve(FakeListener(stranger), car, "test.app", onTrip = { false }, backup = {}) { _, _ -> token }
        assertTrue(stranger.closed)
        assertTrue(stranger.received.isEmpty())
    }
}

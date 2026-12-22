package no.lionflow.app.bluetooth

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class CeaSessionTest {
    private val token = JSONObject().put("token", "T").put("token_signature", "S")
    private var opened = 0
    private val asked = mutableListOf<Pair<String, Boolean>>()

    @Before fun reset() = BtSession.reset()

    private fun session(car: FakeCar, give: JSONObject? = token) = CeaSession(
        car.input, car.output, car.name, "001122334455", "test.app",
        token = { data, rejected -> asked += data to rejected; give }, onOpen = { opened++ },
        timeoutMs = 2_000, keepAliveMs = 20,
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
        assertFalse("no trip may be read or confirmed", signals(car).any { "Trip" in it })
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
        CeaServer.serve(FakeListener(stranger), car, "test.app") { _, _ -> token }
        assertTrue(stranger.closed)
        assertTrue(stranger.received.isEmpty())
    }
}

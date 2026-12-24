package no.lionflow.app.bluetooth

import java.io.IOException
import kotlinx.coroutines.runBlocking
import no.lionflow.app.api.ApiException
import org.json.JSONException
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** All secrets here are made up. */
class CeaLogTest {
    private val lines = mutableListOf<String>()
    private val secrets = listOf(
        "TESTVIN0000000001", "00:11:22:33:44:55", "001122334455", "TEST CAR", "cust-secret-99", "tok-SECRET-abc123",
        "sig-SECRET-xyz789", "Q0FS", "U0lH", "test-key", "59.912345", "Ada Lovelace", "access-SECRET-0001",
    )
    private val car = BtCar("TESTVIN0000000001", "c", BtEnergy.Petrol, "00:11:22:33:44:55", emptySet(), "cust-secret-99", "", "peugeot", "NO")

    @Before fun setUp() {
        BtSession.reset(); CeaLog.reset()
        CeaLog.sink = { synchronized(lines) { lines += it } }
    }

    @After fun tearDown() { CeaLog.sink = {}; CeaLog.reset() }

    private fun assertClean() {
        val all = lines.joinToString("\n")
        secrets.forEach { assertFalse("leaked $it in:\n$all", all.contains(it)) }
    }

    private fun serve(link: CeaLink, fetch: suspend (BtCar, String) -> JSONObject) = runBlocking {
        val store = BtCarStore(MemoryBtStorage()).apply { add(car) }
        val tokens = CeaTokens(store, fetch, { true })
        CeaServer.serve(FakeListener(link), car, "test.app", onTrip = { false }, backup = {}) { data, rejected -> tokens.tokenFor(car, data, rejected) }
    }

    @Test fun aWholeSessionIsTracedWithoutSecrets() {
        val signed = java.util.Base64.getEncoder().encodeToString("""{"expires_in":604800,"access_token":"tok-SECRET-abc123"}""".toByteArray())
        serve(FakeCar()) { _, _ -> JSONObject().put("token", signed).put("token_signature", "sig-SECRET-xyz789") }
        val all = lines.joinToString("\n")
        listOf(
            "accept", "accepted", "out: GET CEA.Protocol.SupportedVersions", "CarData received", "fetching", "stored",
            "out: SET CEA.Permission.List session.open", "status=200 sessioncmd=Opened", "session open", "closed by the car",
        ).forEach { assertTrue("missing $it in:\n$all", all.contains(it)) }
        assertFalse(all.contains(signed))
        assertClean()
    }

    @Test fun aFailedFetchShowsOnlyClassAndCode() {
        serve(FakeCar()) { _, _ -> throw ApiException(403, "denied for cust-secret-99 TESTVIN0000000001 Ada Lovelace") }
        assertTrue(lines.any { it.endsWith("token: fetch failed: ApiException (HTTP 403)") })
        assertClean()
    }

    @Test fun exceptionMessagesAreFilteredByClassAndContent() {
        assertEquals("JSONException", CeaLog.error(JSONException("Unterminated object at {\"token\":\"tok-SECRET-abc123\"")))
        assertEquals("IllegalArgumentException", CeaLog.error(IllegalArgumentException("Ada Lovelace")))
        assertEquals("IOException: the car doesn't answer", CeaLog.error(IOException("the car doesn't answer")))
        CeaLog.add(CeaLog.error(IOException(
            "cea://TEST CAR@001122334455:0 https://x/y?t=1 00:11:22:33:44:55 TESTVIN0000000001 access-SECRET-0001 59.912345")))
        CeaLog.add(CeaLog.word("tok-SECRET-abc123"))
        assertClean()
    }

    @Test fun aRepeatedLineIsSkippedForAMinute() {
        var time = 0L
        CeaLog.now = { time }
        try {
            CeaLog.add("x"); CeaLog.add("x"); time = 61_000; CeaLog.add("x")
            assertEquals(2, lines.size)
        } finally { CeaLog.now = System::currentTimeMillis }
    }
}

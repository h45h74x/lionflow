package no.lionflow.app.bluetooth

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** The car ended the session or refused to open it. */
class CeaRefused(message: String) : IOException(message)

/**
 * One session with the car over an open link: hello, CarData, session.open, one read of the trips, then keep-alive
 * until the car closes. It confirms no trip, so the car keeps them all for other apps.
 */
class CeaSession(
    private val input: InputStream,
    private val output: OutputStream,
    private val carName: String,
    /** The car's Bluetooth address, 12 hex digits without colons. */
    private val carAddress: String,
    private val appId: String,
    /** The token to send for this CarData, or null when there is none. [rejected]: the car refused the last one. */
    private val token: suspend (carData: String, rejected: Boolean) -> JSONObject?,
    private val onOpen: () -> Unit,
    /** A trip the car sent, stored or just ended. */
    private val onTrip: (JSONObject) -> Unit = {},
    private val timeoutMs: Long = 6_000,
    private val keepAliveMs: Long = 7_000,
) {
    private val replies = Channel<JSONObject>(Channel.UNLIMITED)
    private var source = "cea://$appId@020000000000:0"
    private var target = "cea://$carName@$carAddress:0"
    private var sessionKey = NO_KEY

    /** Returns when the car closes the session; throws when the link drops or the car doesn't answer. The caller closes the link. */
    suspend fun run() {
        thread(isDaemon = true, name = "cea-read") {
            try {
                while (true) replies.trySend(JSONObject(CeaFrame.read(input)))
            } catch (e: Throwable) { // also StackOverflowError: a deeply nested message must not crash the app
                CeaLog.add("reading stopped: ${CeaLog.error(e)}")
                replies.close(IOException("car link lost")) // no cause: a parse error would carry message content
            }
        }
        val hello = request(get(VERSIONS))
        // The car assigns the connection number: use its addresses from here on.
        hello.optString("srcid").takeIf { it.isNotEmpty() }?.let { target = it }
        hello.optString("dstid").takeIf { it.isNotEmpty() }?.let { source = it }

        val carData = result(request(get(CAR_DATA)), CAR_DATA) as? JSONObject ?: throw CeaRefused("no CarData")
        CeaLog.add("CarData received")
        var open = open(token(carData.toString(), false) ?: run { CeaLog.add("no token: session not opened"); return })
        if (!opened(open)) open = open(token(carData.toString(), true) ?: throw CeaRefused("not opened"))
        if (!opened(open)) throw CeaRefused("not opened")
        sessionKey = open.getString("sessionKey")
        onOpen()
        CeaLog.add("session open, keep-alive runs")

        var keepAlives = 0
        try {
            sync()
            while (true) {
                // While idle the car sends trip events, and the end of the session.
                val closed = await(keepAliveMs) { m -> isClosed(m).also { if (!it && isNotify(m)) take(m, CURRENT_TRIP) } }
                if (closed != null) return CeaLog.add("in: session closed by the car after $keepAlives keep-alives")
                request(get(VERSIONS), quiet = true)
                keepAlives++
            }
        } catch (e: CeaRefused) {
            CeaLog.add("keep-alive ended after $keepAlives: ${CeaLog.error(e)}")
        }
    }

    /** Subscribes to ended drives and reads the oldest stored trip. The next one would need AckTrip, which is never sent. */
    private suspend fun sync() {
        step(message("SET", ACTIVATE, 1))
        step(message("SUBSCRIBE", CURRENT_TRIP, ""), alsoOk = "409") // 409: the subscription exists already
        val reply = step(get(TRIP_COUNT)) ?: return
        val count = (result(reply, TRIP_COUNT) as? Number)?.toInt() ?: return CeaLog.add("trip count: bad data")
        CeaLog.add("trips stored in the car: $count")
        if (count > 0) step(get(STORED_TRIP))?.let { take(it, STORED_TRIP) }
    }

    /** The reply when the car answered with success. A failed step is logged and the session goes on. */
    private suspend fun step(msg: JSONObject, alsoOk: String = "200"): JSONObject? {
        val reply = send(msg) ?: return null
        val status = reply.optJSONObject("payload")?.optString("status")
        if (status == "200" || status == alsoOk) return reply
        CeaLog.add("failed: ${name(msg)}, status=${CeaLog.word(status)}")
        return null
    }

    private fun take(m: JSONObject, signal: String) {
        // No object: the null event that follows each trip.
        val trip = result(m, signal) as? JSONObject ?: return
        try {
            onTrip(trip)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CeaLog.add("trip not stored: ${CeaLog.error(e)}")
        }
    }

    private suspend fun open(token: JSONObject) =
        request(message("SET", CEA_PERMISSION, token, command = "session.open"))

    private fun opened(reply: JSONObject) = reply.optString("sessioncmd") == "Opened" && reply.optString("sessionKey").isNotEmpty()
    private fun isClosed(m: JSONObject) = m.optString("sessioncmd") == "Closed"
    private fun isNotify(m: JSONObject) = m.optJSONObject("payload")?.optString("type") == "NOTIFY"

    private fun get(signal: String) = message("GET", signal, "")

    private fun message(type: String, signal: String, value: Any, command: String? = null) = JSONObject()
        .put("id", UUID.randomUUID().toString()).put("ver", "1.0.6")
        .put("srcid", source).put("dstid", target).put("sessionKey", sessionKey)
        .put("timestamp", TIMESTAMP.format(Instant.now()))
        .apply { command?.let { put("sessioncmd", it) } }
        .put("payload", JSONObject().put("type", type).put("query", JSONArray().put(JSONObject().put(signal, value))))

    private suspend fun request(msg: JSONObject, quiet: Boolean = false): JSONObject =
        send(msg, quiet) ?: throw IOException("the car doesn't answer")

    /** Sends [msg] and waits for the reply with its id; sends it again when the car stays silent. Null: no reply. */
    private suspend fun send(msg: JSONObject, quiet: Boolean = false): JSONObject? {
        val name = name(msg)
        // org.json writes "/" as "\/": send base64 as it is, like the car does.
        val bytes = CeaFrame.encode(msg.toString().replace("\\/", "/"))
        repeat(3) { attempt ->
            if (!quiet) CeaLog.add("out: $name (try ${attempt + 1} of 3)")
            withContext(Dispatchers.IO) { output.write(bytes); output.flush() }
            val reply = await(timeoutMs) { m ->
                // An event carries the id of the SUBSCRIBE: it is never a reply.
                if (!isNotify(m) && m.optString("id") == msg.getString("id")) return@await true
                if (isNotify(m)) take(m, CURRENT_TRIP) else CeaLog.add("in: unrelated ${describe(m)}")
                if (isClosed(m)) throw CeaRefused("closed by the car")
                false
            }
            if (reply != null) {
                if (!quiet) CeaLog.add("in: reply to $name: ${describe(reply)}")
                return reply
            }
            CeaLog.add("no reply to $name (try ${attempt + 1} of 3)")
            delay(1) // lets cancellation in between tries
        }
        return null
    }

    /**
     * The first message [wanted] accepts within [ms] in total, or null. With select a message is either received or
     * stays queued: a timeout around receive() can drop one that arrives as the time runs out.
     */
    @OptIn(ExperimentalCoroutinesApi::class) // onTimeout
    private suspend fun await(ms: Long, wanted: (JSONObject) -> Boolean): JSONObject? {
        val end = System.nanoTime() + ms * 1_000_000
        while (true) {
            val left = end - System.nanoTime()
            if (left <= 0) return null
            val m = select<JSONObject?> {
                replies.onReceive { it }
                onTimeout(left / 1_000_000 + 1) { null }
            } ?: return null
            if (wanted(m)) return m
        }
    }

    /** For the log: the message's type, signal name and command, never its values. */
    private fun name(m: JSONObject): String {
        val p = m.optJSONObject("payload")
        val signal = p?.optJSONArray("query")?.optJSONObject(0)?.keys()?.asSequence()?.firstOrNull()
        val command = m.optString("sessioncmd").takeIf { it.isNotEmpty() }?.let { " " + CeaLog.word(it) }.orEmpty()
        return "${CeaLog.word(p?.optString("type"))} ${CeaLog.word(signal)}$command"
    }

    private fun describe(m: JSONObject) =
        "status=${CeaLog.word(m.optJSONObject("payload")?.optString("status"))} sessioncmd=${CeaLog.word(m.optString("sessioncmd"))}"

    private fun result(reply: JSONObject, signal: String): Any? {
        val result = reply.optJSONObject("payload")?.optJSONArray("result") ?: return null
        return (0 until result.length()).firstNotNullOfOrNull { result.optJSONObject(it)?.opt(signal) }
    }

    private companion object {
        val TIMESTAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)
        const val NO_KEY = "00000000-0000-0000-0000-000000000000"
        const val VERSIONS = "CEA.Protocol.SupportedVersions"
        const val CAR_DATA = "CEA.VehicleData.Configuration.UIN"
        const val CEA_PERMISSION = "CEA.Permission.List"
        const val ACTIVATE = "CEA.SmartApps.activate"
        const val CURRENT_TRIP = "CEA.SmartApps.CurrentTrip"
        const val TRIP_COUNT = "CEA.SmartApps.TripCount"
        const val STORED_TRIP = "CEA.SmartApps.StoredTrip"
    }
}

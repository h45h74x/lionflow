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
 * One session with the car over an open link: hello, CarData, session.open, then every stored trip (read, back up,
 * store, AckTrip), then keep-alive until the car closes or the link drops. A missed keep-alive only gets logged.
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
    /** A trip the car sent, stored or just ended. False or a throw: it was not saved and is not acknowledged. */
    private val onTrip: (JSONObject) -> Boolean,
    /** The raw copy written before each acknowledgement (see [TripBackup]). Throws when it failed: nothing is acknowledged then. */
    private val backup: (JSONObject) -> Unit,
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
                // Only a read error ends the session: a car that is slow to answer may still send the end of a drive.
                if (send(get(VERSIONS), quiet = true) == null) CeaLog.add("keep-alive missed after $keepAlives, link kept")
                keepAlives++
            }
        } catch (e: CeaRefused) {
            CeaLog.add("keep-alive ended after $keepAlives: ${CeaLog.error(e)}")
        }
    }

    /** Subscribes to ended drives, then reads every stored trip: back it up, store it, only then AckTrip, until the car has none. */
    private suspend fun sync() {
        step(message("SET", ACTIVATE, 1))
        step(message("SUBSCRIBE", CURRENT_TRIP, ""), alsoOk = "409") // 409: the subscription exists already
        var count = tripCount() ?: return
        CeaLog.add("trips stored in the car: $count")
        var done = 0
        var last: Any? = null
        while (count > 0) {
            if (done >= MAX_TRIPS) return CeaLog.add("trip loop: safety cap of $MAX_TRIPS reached, $count left in the car")
            val trip = step(get(STORED_TRIP))?.let { result(it, STORED_TRIP) as? JSONObject } ?: return CeaLog.add("trip loop: no usable trip, stopped with $count in the car")
            val number = trip.opt(TRIP_NUMBER).takeUnless { it == JSONObject.NULL }
            if (number == null || number == last) return CeaLog.add("trip loop: no new trip number, stopped with $count in the car")
            CeaLog.add("in: trip data ${CeaLog.word(STORED_TRIP)}")
            if (!keep(trip)) return CeaLog.add("trip loop: not saved, trip stays in the car")
            if (step(message("SET", ACK_TRIP, number)) == null) return CeaLog.add("trip loop: AckTrip not confirmed, stopped")
            CeaLog.add("AckTrip confirmed")
            last = number
            done++
            count = tripCount() ?: return
        }
        CeaLog.add("trip loop done: $done acknowledged, car has $count")
    }

    private suspend fun tripCount(): Int? {
        val reply = step(get(TRIP_COUNT)) ?: return null
        return (result(reply, TRIP_COUNT) as? Number)?.toInt().also { if (it == null) CeaLog.add("trip count: bad data") }
    }

    /** Raw backup first, then the store. True when both worked: only then may the car forget the trip. */
    private fun keep(trip: JSONObject): Boolean {
        try {
            backup(trip)
            CeaLog.add("trip backup written")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CeaLog.add("trip backup failed: ${CeaLog.error(e)}")
            return false
        }
        try {
            return onTrip(trip)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CeaLog.add("trip not stored: ${CeaLog.error(e)}")
            return false
        }
    }

    /** The reply when the car answered with success. A failed step is logged and the session goes on. */
    private suspend fun step(msg: JSONObject, alsoOk: String = "200"): JSONObject? {
        val reply = send(msg) ?: return null
        val status = reply.optJSONObject("payload")?.optString("status")
        if (status == "200" || status == alsoOk) return reply
        CeaLog.add("failed: ${name(msg)}, status=${CeaLog.word(status)}")
        return null
    }

    /** A trip from the CurrentTrip event: backed up and stored, but left in the car; the next connect's loop acknowledges it. */
    private fun take(m: JSONObject, signal: String) {
        // No object: the null event that follows each trip.
        val trip = result(m, signal) as? JSONObject ?: return
        CeaLog.add("in: trip data ${CeaLog.word(signal)}")
        keep(trip)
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
        const val ACK_TRIP = "CEA.SmartApps.AckTrip"
        const val TRIP_NUMBER = "CEA.SmartApps.TripNumber"
        const val MAX_TRIPS = 50
    }
}

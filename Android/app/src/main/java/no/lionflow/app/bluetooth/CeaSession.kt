package no.lionflow.app.bluetooth

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/** The car ended the session or refused to open it. */
class CeaRefused(message: String) : IOException(message)

/**
 * One session with the car over an open link: hello, CarData, session.open, then keep-alive until the car closes.
 * It reads no trips and confirms none.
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

        val carData = value(request(get(CAR_DATA)), CAR_DATA) ?: throw CeaRefused("no CarData")
        CeaLog.add("CarData received")
        var open = open(token(carData.toString(), false) ?: run { CeaLog.add("no token: session not opened"); return })
        if (!opened(open)) open = open(token(carData.toString(), true) ?: throw CeaRefused("not opened"))
        if (!opened(open)) throw CeaRefused("not opened")
        sessionKey = open.getString("sessionKey")
        onOpen()
        CeaLog.add("session open, keep-alive runs")

        var keepAlives = 0
        while (true) {
            // Anything the car sends on its own while idle matters only when it ends the session.
            val closed = withTimeoutOrNull(keepAliveMs) {
                while (!isClosed(replies.receive())) Unit
                true
            }
            if (closed == true) return CeaLog.add("in: session closed by the car after $keepAlives keep-alives")
            try { request(get(VERSIONS), quiet = true); keepAlives++ } catch (e: CeaRefused) {
                return CeaLog.add("keep-alive ended after $keepAlives: ${CeaLog.error(e)}")
            }
        }
    }

    private suspend fun open(token: JSONObject) =
        request(message("SET", CEA_PERMISSION, token, command = "session.open"))

    private fun opened(reply: JSONObject) = reply.optString("sessioncmd") == "Opened" && reply.optString("sessionKey").isNotEmpty()
    private fun isClosed(m: JSONObject) = m.optString("sessioncmd") == "Closed"

    private fun get(signal: String) = message("GET", signal, "")

    private fun message(type: String, signal: String, value: Any, command: String? = null) = JSONObject()
        .put("id", UUID.randomUUID().toString()).put("ver", "1.0.6")
        .put("srcid", source).put("dstid", target).put("sessionKey", sessionKey)
        .put("timestamp", TIMESTAMP.format(Instant.now()))
        .apply { command?.let { put("sessioncmd", it) } }
        .put("payload", JSONObject().put("type", type).put("query", JSONArray().put(JSONObject().put(signal, value))))

    /** Sends [msg] and waits for the reply with its id; sends it again when the car stays silent. */
    private suspend fun request(msg: JSONObject, quiet: Boolean = false): JSONObject {
        val name = name(msg)
        // org.json writes "/" as "\/": send base64 as it is, like the car does.
        val bytes = CeaFrame.encode(msg.toString().replace("\\/", "/"))
        repeat(3) { attempt ->
            if (!quiet) CeaLog.add("out: $name (try ${attempt + 1} of 3)")
            withContext(Dispatchers.IO) { output.write(bytes); output.flush() }
            val reply = withTimeoutOrNull(timeoutMs) {
                var m = replies.receive()
                while (m.optString("id") != msg.getString("id")) {
                    CeaLog.add("in: unrelated ${describe(m)}")
                    if (isClosed(m)) throw CeaRefused("closed by the car")
                    m = replies.receive()
                }
                m
            }
            if (reply != null) {
                if (!quiet) CeaLog.add("in: reply to $name: ${describe(reply)}")
                return reply
            }
            CeaLog.add("no reply to $name (try ${attempt + 1} of 3)")
            delay(1) // lets cancellation in between tries
        }
        throw IOException("the car doesn't answer")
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

    private fun value(reply: JSONObject, signal: String): JSONObject? {
        val result = reply.optJSONObject("payload")?.optJSONArray("result") ?: return null
        return (0 until result.length()).firstNotNullOfOrNull { result.optJSONObject(it)?.optJSONObject(signal) }
    }

    private companion object {
        val TIMESTAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)
        const val NO_KEY = "00000000-0000-0000-0000-000000000000"
        const val VERSIONS = "CEA.Protocol.SupportedVersions"
        const val CAR_DATA = "CEA.VehicleData.Configuration.UIN"
        const val CEA_PERMISSION = "CEA.Permission.List"
    }
}

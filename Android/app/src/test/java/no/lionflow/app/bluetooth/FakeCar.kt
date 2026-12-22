package no.lionflow.app.bluetooth

import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.Collections
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONObject

/** A scripted car on the other end of a link. All data is made up. */
class FakeCar(
    override val address: String = "00:11:22:33:44:55",
    /** The open request number (from 1) that the car accepts; 0 = none. */
    private val acceptOpen: Int = 1,
    private val keepAlivesBeforeClose: Int = 1,
) : CeaLink {
    override val name = "TEST CAR"
    override val input = PipedInputStream(1 shl 16)
    private val toPhone = PipedOutputStream(input)
    private val fromPhone = PipedInputStream(1 shl 16)
    override val output = PipedOutputStream(fromPhone)
    val received: MutableList<JSONObject> = Collections.synchronizedList(mutableListOf<JSONObject>())
    var closed = false

    init {
        thread(isDaemon = true) {
            var opens = 0
            var idle = 0
            try {
                while (true) {
                    val m = JSONObject(CeaFrame.read(fromPhone))
                    received += m
                    val signal = m.getJSONObject("payload").getJSONArray("query").getJSONObject(0).keys().next()
                    val reply = JSONObject().put("id", m.getString("id")).put("sessionKey", m.getString("sessionKey"))
                        .put("srcid", "cea://TESTUNIT@001122334455:3").put("dstid", "cea://test.app@020000000000:3")
                    val payload = JSONObject().put("type", "REPLY").put("status", "200")
                    when {
                        m.optString("sessioncmd") == "session.open" ->
                            if (++opens == acceptOpen) reply.put("sessioncmd", "Opened").put("sessionKey", "test-key")
                        signal == "CEA.VehicleData.Configuration.UIN" -> payload.put("result", JSONArray().put(
                            JSONObject().put(signal, JSONObject().put("CarData", "Q0FS").put("CarData_signature", "U0lH"))))
                        m.getString("sessionKey") == "test-key" && ++idle > keepAlivesBeforeClose ->
                            reply.put("id", "FFFFFFFF").put("sessioncmd", "Closed")
                    }
                    toPhone.write(CeaFrame.encode(reply.put("payload", payload).toString()))
                    toPhone.flush()
                }
            } catch (_: Exception) { }
        }
    }

    override fun close() {
        closed = true
        runCatching { output.close() }
        runCatching { toPhone.close() }
    }
}

/** Gives out [links] one after the other, then reports the listener closed. */
class FakeListener(vararg links: CeaLink) : CeaListener {
    private val queue = ArrayDeque(links.toList())
    override fun accept() = queue.removeFirstOrNull() ?: throw java.io.IOException("closed")
    override fun close() {}
}

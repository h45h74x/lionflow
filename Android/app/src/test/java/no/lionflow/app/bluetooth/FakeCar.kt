package no.lionflow.app.bluetooth

import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.Collections
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONObject

/** A scripted car on the other end of a link. All data is made up. */
class FakeCar(
    override val address: String = "00:11:22:33:44:55",
    /** The open request number (from 1) that the car accepts; 0 = none. */
    private val acceptOpen: Int = 1,
    private val keepAlivesBeforeClose: Int = 1,
    private val tripCount: Int = 0,
    private val storedTrip: Any? = null,
    /** Reply status by signal; "200" when not listed. */
    private val statuses: Map<String, String> = emptyMap(),
    /** Signals that get no reply. */
    private val silent: Set<String> = emptySet(),
    /** The car ends the session instead of answering this signal. */
    private val closeOn: String? = null,
    /** CurrentTrip events sent before the reply to a signal; null values become JSON null. */
    private val notifyBefore: Map<String, List<Any?>> = emptyMap(),
    /** CurrentTrip events sent on the car's own, after the reply to TripCount. */
    private val notifyAfterCount: List<Any?> = emptyList(),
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
            var subscribeId = ""
            fun send(j: JSONObject) = synchronized(toPhone) { toPhone.write(CeaFrame.encode(j.toString())); toPhone.flush() }
            val sendingFlag = java.util.concurrent.atomic.AtomicBoolean()
            fun notify(trip: Any?) = send(JSONObject().put("id", subscribeId).put("payload", JSONObject().put("type", "NOTIFY")
                .put("result", JSONArray().put(JSONObject().put("CEA.SmartApps.CurrentTrip", trip ?: JSONObject.NULL)))))
            try {
                while (true) {
                    val m = JSONObject(CeaFrame.read(fromPhone))
                    received += m
                    everything += m
                    val signal = m.getJSONObject("payload").getJSONArray("query").getJSONObject(0).keys().next()
                    val reply = JSONObject().put("id", m.getString("id")).put("sessionKey", m.getString("sessionKey"))
                        .put("srcid", "cea://TESTUNIT@001122334455:3").put("dstid", "cea://test.app@020000000000:3")
                    val payload = JSONObject().put("type", "REPLY").put("status", statuses[signal] ?: "200")
                    fun result(v: Any) = payload.put("result", JSONArray().put(JSONObject().put(signal, v)))
                    if (signal == "CEA.SmartApps.CurrentTrip") subscribeId = m.getString("id")
                    notifyBefore[signal]?.forEach { notify(it) }
                    if (signal in silent) continue
                    when {
                        m.optString("sessioncmd") == "session.open" ->
                            if (++opens == acceptOpen) reply.put("sessioncmd", "Opened").put("sessionKey", "test-key")
                        signal == "CEA.VehicleData.Configuration.UIN" ->
                            result(JSONObject().put("CarData", "Q0FS").put("CarData_signature", "U0lH"))
                        signal == closeOn -> reply.put("id", "FFFFFFFF").put("sessioncmd", "Closed")
                        signal == "CEA.SmartApps.TripCount" -> result(tripCount)
                        signal == "CEA.SmartApps.StoredTrip" -> storedTrip?.let { result(it) }
                        signal == "CEA.Protocol.SupportedVersions" && m.getString("sessionKey") == "test-key" && ++idle > keepAlivesBeforeClose && !sendingFlag.get() ->
                            reply.put("id", "FFFFFFFF").put("sessioncmd", "Closed")
                    }
                    send(reply.put("payload", payload))
                    // From its own thread, spread over time: the car keeps answering while it sends events.
                    if (signal == "CEA.SmartApps.TripCount" && notifyAfterCount.isNotEmpty()) {
                        sendingFlag.set(true)
                        thread(isDaemon = true) {
                            for (trip in notifyAfterCount) { LockSupport.parkNanos(200_000); runCatching { notify(trip) } }
                            sendingFlag.set(false)
                            Thread.sleep(5_000) // a pipe breaks when its last writer's thread ends
                        }
                    }
                }
            } catch (_: Exception) { }
        }
    }

    override fun close() {
        closed = true
        runCatching { output.close() }
        runCatching { toPhone.close() }
    }

    companion object {
        /** Everything any fake car has received, for the "never confirm a trip" check after each test. */
        val everything: MutableList<JSONObject> = Collections.synchronizedList(mutableListOf<JSONObject>())
        fun assertNoTripConfirmed() = org.junit.Assert.assertTrue("AckTrip sent", synchronized(everything) { everything.none { "AckTrip" in it.toString() } })

        /** A made-up trip as the car sends it. Times are local with a wrong Z. */
        fun trip(number: Int = 7, start: String = "2026-01-02T17:14:42.000Z", end: String = "2026-01-02T17:24:42.000Z"): JSONObject = JSONObject()
            .put("CEA.SmartApps.TripNumber", number)
            .put("CEA.SmartApps.TripStart.Time", start).put("CEA.SmartApps.TripEnd.Time", end)
            .put("CEA.SmartApps.TripStart.Mileage", "12340.0").put("CEA.SmartApps.TripEnd.Mileage", "12343.3")
            .put("CEA.SmartApps.TripFuelConsumption", "0.3")
            .put("CEA.VehicleData.Maintenance.FuelLevel", 55).put("CEA.VehicleData.Engine.FuelAutonomy", 420)
            .put("CEA.VehicleData.Maintenance.DaysForNextMaintenance", 200)
            .put("CEA.VehicleData.Maintenance.KMBeforeNextMaintenance", 9000)
            .put("CEA.VehicleData.Maintenance.MaintenanceExceed", false)
            .put("CEA.SmartApps.TripEnd.GPS.Current", "longitude_position:10.1234,latitude_position:59.1234,altitude_position:0,country:XX,city:a,b")
            .put("CEA.SmartApps.TripEnd.GPS.Quality", "ff")
    }
}

/** Gives out [links] one after the other, then reports the listener closed. */
class FakeListener(vararg links: CeaLink) : CeaListener {
    private val queue = ArrayDeque(links.toList())
    override fun accept() = queue.removeFirstOrNull() ?: throw java.io.IOException("closed")
    override fun close() {}
}

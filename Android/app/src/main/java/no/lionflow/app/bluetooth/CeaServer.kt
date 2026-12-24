package no.lionflow.app.bluetooth

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import org.json.JSONObject

/** One connection from a device; [address] is "AA:BB:CC:DD:EE:FF". */
interface CeaLink : Closeable {
    val address: String
    val name: String
    val input: InputStream
    val output: OutputStream
}

interface CeaListener : Closeable {
    fun accept(): CeaLink
}

/** Takes the car's connections one at a time until the listener is closed. */
object CeaServer {
    suspend fun serve(
        listener: CeaListener, car: BtCar, appId: String, onTrip: (JSONObject) -> Boolean = { true },
        backup: (JSONObject) -> Unit = {},
        token: suspend (carData: String, rejected: Boolean) -> JSONObject?,
    ) {
        while (true) {
            CeaLog.add("waiting for the car (accept)")
            val link = try {
                runInterruptible(Dispatchers.IO) { listener.accept() }
            } catch (e: IOException) {
                CeaLog.add("accept ended: ${CeaLog.error(e)}")
                return
            }
            link.use {
                // Only the chosen car gets a session: any paired device could open this channel and ask for the token.
                if (!link.address.equals(car.deviceAddress, ignoreCase = true)) {
                    CeaLog.add("connection closed: from another device than the chosen car")
                    return@use
                }
                CeaLog.add("connection from the car accepted")
                try {
                    CeaSession(
                        link.input, link.output, link.name, link.address.replace(":", "").uppercase(), appId, token,
                        onOpen = { BtSession.connected(car.vin) }, onTrip = onTrip, backup = backup,
                    ).run()
                    CeaLog.add("session ended")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: CeaRefused) {
                    CeaLog.add("disconnected: ${CeaLog.error(e)}")
                    BtSession.problem(car.vin, "The car didn't accept the connection")
                } catch (e: Exception) {
                    // The link dropped. Never the raw message: it can hold the VIN and tokens.
                    CeaLog.add("disconnected: ${CeaLog.error(e)}")
                } finally {
                    BtSession.disconnected(car.vin)
                }
            }
        }
    }
}

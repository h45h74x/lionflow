package no.lionflow.app.bluetooth

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class BtSessionTest {
    private val vin = "VF3SAMPLE00000000"
    private val s get() = BtSession.state.value
    @Before fun reset() = BtSession.reset()

    @Test fun nothingIsConnectedAtStart() {
        assertFalse(s.isConnected(vin)); assertFalse(s.isConnected(null)); assertEquals(0, s.importedCount(vin))
    }

    @Test fun connectionIsPerCar() {
        BtSession.connected(vin)
        assertTrue(s.isConnected(vin)); assertFalse(s.isConnected("OTHER"))
        BtSession.disconnected("OTHER"); assertTrue(s.isConnected(vin))
        BtSession.disconnected(vin); assertFalse(s.isConnected(vin))
    }

    @Test fun connectedAtIsSetAndCleared() {
        assertNull(s.connectedAt)
        BtSession.connected(vin, 1234L); assertEquals(1234L, s.connectedAt)
        BtSession.disconnected("OTHER"); assertEquals(1234L, s.connectedAt)
        BtSession.disconnected(vin); assertNull(s.connectedAt)
    }

    @Test fun sameTripCountsOnce() {
        BtSession.imported(vin, listOf("a", "b", "a")); BtSession.imported(vin, listOf("b"))
        BtSession.imported("OTHER", listOf("a"))
        assertEquals(2, s.importedCount(vin)); assertEquals(1, s.importedCount("OTHER"))
    }
}

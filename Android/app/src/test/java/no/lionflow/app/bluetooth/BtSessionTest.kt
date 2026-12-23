package no.lionflow.app.bluetooth

import java.io.File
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

    @Test fun fileImportCountsOnlyNewTrips() {
        val store = BtCarStore(MemoryBtStorage())
        val v = MypImport.parse(File("src/test/resources/myp/sample.myp").readText()).single()
        MypImport.apply(store, v)
        assertEquals(3, s.importedCount(vin))
        MypImport.apply(store, v)
        assertEquals(3, s.importedCount(vin))
        BtSession.reset() // next app session, trips already stored
        MypImport.apply(store, v)
        assertEquals(0, s.importedCount(vin))
        assertFalse("a file import is not a connection", s.isConnected(vin))
    }
}

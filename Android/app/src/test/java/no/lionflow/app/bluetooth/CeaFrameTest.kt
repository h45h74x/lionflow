package no.lionflow.app.bluetooth

import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CeaFrameTest {
    /** Hands out one byte per read, as a link that splits messages would. */
    private fun trickle(b: ByteArray): InputStream = object : FilterInputStream(ByteArrayInputStream(b)) {
        override fun read(buf: ByteArray, off: Int, len: Int) = super.read(buf, off, minOf(len, 1))
    }

    @Test fun layout() {
        assertEquals(listOf(0xA5, 0, 2, '{'.code, '}'.code, '{'.code xor '}'.code), CeaFrame.encode("{}").map { it.toInt() and 0xFF })
    }

    @Test fun splitAndJoinedStreams() {
        val long = "x".repeat(700) + "å"
        val input = trickle(byteArrayOf(1, 2) + CeaFrame.encode("a") + CeaFrame.encode(long))
        assertEquals("a", CeaFrame.read(input))
        assertEquals(long, CeaFrame.read(input))
        assertThrows(IOException::class.java) { CeaFrame.read(input) }
    }

    @Test fun badChecksumAndCutOff() {
        val f = CeaFrame.encode("abc")
        assertThrows(IOException::class.java) { CeaFrame.read(ByteArrayInputStream(f.copyOf().also { it[it.lastIndex]++ })) }
        assertThrows(IOException::class.java) { CeaFrame.read(ByteArrayInputStream(f.copyOf(f.size - 2))) }
        assertThrows(IllegalArgumentException::class.java) { CeaFrame.encode("x".repeat(70_000)) }
    }
}

package no.lionflow.app.bluetooth

import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/** One message on the car link: A5, length (2 bytes, big-endian), UTF-8 JSON, XOR of the JSON bytes. */
object CeaFrame {
    private const val START = 0xA5

    fun encode(json: String): ByteArray {
        val body = json.toByteArray(Charsets.UTF_8)
        require(body.size <= 0xFFFF) { "message too long" }
        return byteArrayOf(START.toByte(), (body.size shr 8).toByte(), body.size.toByte()) + body + xor(body)
    }

    /** Blocks until a whole message has arrived. Bytes before a start mark are skipped. */
    fun read(input: InputStream): String {
        while (next(input) != START) Unit
        val length = (next(input) shl 8) or next(input)
        val body = ByteArray(length)
        var got = 0
        while (got < length) {
            val n = input.read(body, got, length - got)
            if (n < 0) throw EOFException()
            got += n
        }
        if (next(input).toByte() != xor(body)) throw IOException("bad checksum")
        return String(body, Charsets.UTF_8)
    }

    private fun next(input: InputStream): Int = input.read().also { if (it < 0) throw EOFException() }
    private fun xor(b: ByteArray): Byte = b.fold(0) { acc, x -> acc xor x.toInt() }.toByte()
}

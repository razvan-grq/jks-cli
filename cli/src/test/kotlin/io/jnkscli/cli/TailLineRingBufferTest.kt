package io.jnkscli.cli

import io.jnkscli.core.model.RuntimeJnksException
import io.jnkscli.core.model.Spec
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TailLineRingBufferTest {
    @Test
    @Spec("IO-01")
    fun `keeps only last N lines verbatim including trailing LF, ANSI escapes, and invalid UTF-8 bytes`() {
        val raw =
            byteArrayOf(
                'l'.code.toByte(), '1'.code.toByte(), '\n'.code.toByte(),
                'l'.code.toByte(), '2'.code.toByte(), '\n'.code.toByte(),
                0x1B, '['.code.toByte(), '3'.code.toByte(), '1'.code.toByte(), 'm'.code.toByte(),
                0xFF.toByte(), 0xFE.toByte(), '\n'.code.toByte(),
                'l'.code.toByte(), '4'.code.toByte(), '\n'.code.toByte(),
            )
        val ring = TailLineRingBuffer(maxLines = 2)
        // Feed byte-by-byte and chunked across line boundaries.
        ring.write(raw, 0, 5)
        ring.write(raw[5].toInt())
        ring.write(raw, 6, raw.size - 6)

        val out = ByteArrayOutputStream()
        val result = ring.writeTo(out)
        val expected = raw.copyOfRange(6, raw.size)
        assertContentEquals(expected, out.toByteArray())
        assertEquals(expected.size.toLong(), result.bytesWritten)
        assertTrue(result.endsWithNewline)
    }

    @Test
    @Spec("IO-01")
    fun `handles empty input, no trailing newline, and fewer lines than maxLines`() {
        val emptyOut = ByteArrayOutputStream()
        val emptyRes = TailLineRingBuffer(3).writeTo(emptyOut)
        assertEquals(0L, emptyRes.bytesWritten)
        assertFalse(emptyRes.endsWithNewline)
        assertEquals(0, emptyOut.size())

        val ring = TailLineRingBuffer(3)
        val payload = "alpha\nbeta".encodeToByteArray()
        ring.write(payload)
        val out = ByteArrayOutputStream()
        val res = ring.writeTo(out)
        assertContentEquals(payload, out.toByteArray())
        assertEquals(payload.size.toLong(), res.bytesWritten)
        assertFalse(res.endsWithNewline)

        val exact = TailLineRingBuffer(2)
        exact.write("a\nb\nc".encodeToByteArray())
        val exactOut = ByteArrayOutputStream()
        val exactRes = exact.writeTo(exactOut)
        assertContentEquals("b\nc".encodeToByteArray(), exactOut.toByteArray())
        assertEquals(3L, exactRes.bytesWritten)
        assertFalse(exactRes.endsWithNewline)
    }

    @Test
    @Spec("IO-01")
    fun `enforces retained byte cap and reclaims bytes on line eviction`() {
        val evicted = TailLineRingBuffer(maxLines = 2, maxRetainedBytes = 10L)
        evicted.write("1234\n5678\n90ab\n".encodeToByteArray())
        val out = ByteArrayOutputStream()
        evicted.writeTo(out)
        assertContentEquals("5678\n90ab\n".encodeToByteArray(), out.toByteArray())

        val overflow = TailLineRingBuffer(maxLines = 2, maxRetainedBytes = 8L)
        assertFailsWith<RuntimeJnksException> {
            overflow.write("123456789".encodeToByteArray())
        }
    }
}

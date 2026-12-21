package io.jkscli.cli

import io.jkscli.core.model.Spec
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.ArrayDeque

internal data class TailWriteResult(
    val bytesWritten: Long,
    val endsWithNewline: Boolean,
)

/**
 * Streaming byte-exact line ring buffer for `jks run log --tail` (`IO-01`).
 *
 * Retains only the last [maxLines] lines verbatim (preserving ANSI escapes, tabs, and non-UTF-8
 * bytes without decoding). A trailing LF (`0x0A`) terminates the preceding line and does not count
 * as an extra blank line, matching POSIX `tail -n`.
 */
@Spec("IO-01")
internal class TailLineRingBuffer(
    private val maxLines: Int,
) : OutputStream() {
    init {
        require(maxLines > 0) { "maxLines must be positive, got $maxLines" }
    }

    private val lines = ArrayDeque<ByteArrayOutputStream>(maxLines.coerceAtMost(1024))
    private var currentLine: ByteArrayOutputStream? = null
    private var lastByteWritten: Byte? = null

    override fun write(b: Int) {
        val byte = b.toByte()
        val line = ensureCurrentLine()
        line.write(b)
        lastByteWritten = byte
        if (byte == LF) {
            currentLine = null
        }
    }

    override fun write(
        b: ByteArray,
        off: Int,
        len: Int,
    ) {
        if (len == 0) return
        var pos = off
        val end = off + len
        while (pos < end) {
            val lfIdx = indexOfLf(b, pos, end)
            val line = ensureCurrentLine()
            if (lfIdx == -1) {
                line.write(b, pos, end - pos)
                lastByteWritten = b[end - 1]
                return
            }
            line.write(b, pos, lfIdx - pos + 1)
            lastByteWritten = LF
            currentLine = null
            pos = lfIdx + 1
        }
    }

    fun writeTo(target: OutputStream): TailWriteResult {
        var total = 0L
        for (line in lines) {
            if (line.size() == 0) continue
            line.writeTo(target)
            total += line.size().toLong()
        }
        return TailWriteResult(bytesWritten = total, endsWithNewline = total > 0L && lastByteWritten == LF)
    }

    private fun ensureCurrentLine(): ByteArrayOutputStream {
        currentLine?.let { return it }
        if (lines.size == maxLines) {
            lines.removeFirst()
        }
        return ByteArrayOutputStream().also {
            lines.addLast(it)
            currentLine = it
        }
    }

    private fun indexOfLf(
        buf: ByteArray,
        from: Int,
        to: Int,
    ): Int {
        for (i in from until to) {
            if (buf[i] == LF) return i
        }
        return -1
    }

    private companion object {
        const val LF: Byte = '\n'.code.toByte()
    }
}

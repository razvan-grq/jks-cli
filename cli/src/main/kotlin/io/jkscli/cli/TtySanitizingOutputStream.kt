package io.jkscli.cli

import io.jkscli.core.model.Spec
import java.io.FilterOutputStream
import java.io.OutputStream
import java.util.Objects

/**
 * Streaming byte filter used ONLY when `run log` writes directly to an interactive TTY (`IO-01`, `CLI-06`).
 * Preserves UTF-8 bytes, `\t`, `\n`, `\r`, and ANSI SGR color sequences (`ESC [ <digits/;> m`),
 * while stripping OSC sequences (`ESC ] ... BEL/ST`), other CSI/ESC sequences, BEL, and C0 controls.
 * Pipes and `-o` file writes bypass this stream completely and remain 100% byte-exact.
 */
@Spec("IO-01", "CLI-06")
internal class TtySanitizingOutputStream(
    private val delegate: OutputStream,
) : FilterOutputStream(delegate) {
    private enum class State { NORMAL, ESC, CSI, OSC, OSC_ESC }

    private var state: State = State.NORMAL
    private val csiBuf = ByteArray(MAX_CSI_PARAMS)
    private var csiLen: Int = 0
    private var csiSgrValid: Boolean = true

    override fun write(b: Int) {
        val v = b and 0xFF
        when (state) {
            State.NORMAL -> handleNormal(v)
            State.ESC -> handleEsc(v)
            State.CSI -> handleCsi(v)
            State.OSC -> handleOsc(v)
            State.OSC_ESC -> handleOscEsc(v)
        }
    }

    override fun write(
        b: ByteArray,
        off: Int,
        len: Int,
    ) {
        Objects.checkFromIndexSize(off, len, b.size)
        var i = off
        val end = off + len
        while (i < end) {
            i =
                if (state == State.NORMAL) {
                    writeNormalChunk(b, i, end)
                } else {
                    write(b[i].toInt() and 0xFF)
                    i + 1
                }
        }
    }

    private fun writeNormalChunk(
        b: ByteArray,
        from: Int,
        end: Int,
    ): Int {
        var i = from
        while (i < end && isSafeNormalByte(b[i].toInt() and 0xFF)) {
            i++
        }
        if (i > from) {
            delegate.write(b, from, i - from)
        }
        if (i < end) {
            write(b[i].toInt() and 0xFF)
            i++
        }
        return i
    }

    private fun isSafeNormalByte(v: Int): Boolean =
        (v >= 0x20 && v != 0x7F) || v == '\t'.code || v == '\n'.code || v == '\r'.code

    private fun handleNormal(v: Int) {
        when {
            v == 0x1B -> state = State.ESC
            isSafeNormalByte(v) -> delegate.write(v)
            else -> Unit // Drop C0 control bytes (including BEL 0x07) and DEL on interactive TTY.
        }
    }

    private fun handleEsc(v: Int) {
        when (v) {
            '['.code -> {
                csiLen = 0
                csiSgrValid = true
                state = State.CSI
            }
            ']'.code -> state = State.OSC
            else -> state = State.NORMAL
        }
    }

    private fun handleCsi(v: Int) {
        when {
            v in 0x40..0x7E -> {
                // Final byte of CSI sequence: allow only SGR color sequences (`...m`) with safe params.
                if (v == 'm'.code && csiSgrValid) {
                    delegate.write(0x1B)
                    delegate.write('['.code)
                    if (csiLen > 0) {
                        delegate.write(csiBuf, 0, csiLen)
                    }
                    delegate.write('m'.code)
                }
                csiLen = 0
                csiSgrValid = true
                state = State.NORMAL
            }
            csiLen < MAX_CSI_PARAMS -> {
                csiBuf[csiLen++] = v.toByte()
                if (v !in '0'.code..'9'.code && v != ';'.code) {
                    csiSgrValid = false
                }
            }
            else -> {
                // Overlong CSI sequence (>64 parameter bytes): never emit truncated or forged SGR.
                csiSgrValid = false
            }
        }
    }

    private fun handleOsc(v: Int) {
        when (v) {
            0x07 -> state = State.NORMAL
            0x1B -> state = State.OSC_ESC
            else -> Unit
        }
    }

    private fun handleOscEsc(v: Int) {
        state = if (v == '\\'.code) State.NORMAL else State.OSC
    }

    private companion object {
        const val MAX_CSI_PARAMS = 64
    }
}

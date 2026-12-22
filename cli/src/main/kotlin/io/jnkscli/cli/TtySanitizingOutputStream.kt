package io.jnkscli.cli

import io.jnkscli.core.model.Spec
import java.io.FilterOutputStream
import java.io.OutputStream
import java.util.Objects

/**
 * Streaming byte filter used ONLY when `run log` writes directly to an interactive TTY (`IO-01`, `CLI-06`).
 * Preserves printable UTF-8 bytes, `\t`, `\n`, `\r`, and 7-bit ANSI SGR color sequences (`ESC [ <digits/;> m`),
 * while stripping 7-bit & UTF-8 8-bit C1 OSC/CSI/ESC sequences, C0/C1 controls, DEL, and Unicode bidi
 * embedding/override/isolate controls (`U+202A..U+202E`, `U+2066..U+2069`).
 * Pipes and `-o` file writes bypass this stream completely and remain 100% byte-exact.
 */
@Spec("IO-01", "CLI-06")
internal class TtySanitizingOutputStream(
    private val delegate: OutputStream,
) : FilterOutputStream(delegate) {
    private enum class State {
        NORMAL,
        ESC,
        CSI,
        OSC,
        OSC_ESC,
        C1_OSC,
        C1_OSC_ESC,
        C1_OSC_C2,
        UTF8_C2,
        UTF8_E2,
        UTF8_E2_80,
        UTF8_E2_81,
    }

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
            State.C1_OSC -> handleC1Osc(v)
            State.C1_OSC_ESC -> handleC1OscEsc(v)
            State.C1_OSC_C2 -> handleC1OscC2(v)
            State.UTF8_C2 -> handleUtf8C2(v)
            State.UTF8_E2 -> handleUtf8E2(v)
            State.UTF8_E2_80 -> handleUtf8E280(v)
            State.UTF8_E2_81 -> handleUtf8E281(v)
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

    fun finish() {
        flushPendingUtf8Prefix()
        csiLen = 0
        csiSgrValid = true
        state = State.NORMAL
        flush()
    }

    override fun close() {
        flushPendingUtf8Prefix()
        super.close()
    }

    private fun flushPendingUtf8Prefix() {
        when (state) {
            State.UTF8_C2 -> delegate.write(UTF8_LEAD_C2)
            State.UTF8_E2 -> delegate.write(UTF8_LEAD_E2)
            State.UTF8_E2_80 -> {
                delegate.write(UTF8_LEAD_E2)
                delegate.write(UTF8_MID_80)
            }
            State.UTF8_E2_81 -> {
                delegate.write(UTF8_LEAD_E2)
                delegate.write(UTF8_MID_81)
            }
            else -> Unit
        }
        state = State.NORMAL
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
        (v >= 0x20 && v != 0x7F && v != UTF8_LEAD_C2 && v != UTF8_LEAD_E2) ||
            v == '\t'.code ||
            v == '\n'.code ||
            v == '\r'.code

    private fun handleNormal(v: Int) {
        when {
            v == 0x1B -> state = State.ESC
            v == UTF8_LEAD_C2 -> state = State.UTF8_C2
            v == UTF8_LEAD_E2 -> state = State.UTF8_E2
            isSafeNormalByte(v) -> delegate.write(v)
            else -> Unit // Drop C0 control bytes (including BEL 0x07) and DEL on interactive TTY.
        }
    }

    private fun handleUtf8C2(v: Int) {
        state = State.NORMAL
        when (v) {
            C1_CSI_LOW -> {
                csiLen = 0
                csiSgrValid = false
                state = State.CSI
            }
            C1_OSC_LOW -> state = State.C1_OSC
            in C1_LOW_MIN..C1_LOW_MAX -> Unit // Drop UTF-8 C1 control (U+0080..U+009F).
            else -> {
                delegate.write(UTF8_LEAD_C2)
                handleNormal(v)
            }
        }
    }

    private fun handleUtf8E2(v: Int) {
        when (v) {
            UTF8_MID_80 -> state = State.UTF8_E2_80
            UTF8_MID_81 -> state = State.UTF8_E2_81
            else -> {
                state = State.NORMAL
                delegate.write(UTF8_LEAD_E2)
                handleNormal(v)
            }
        }
    }

    private fun handleUtf8E280(v: Int) {
        state = State.NORMAL
        if (v in BIDI_EMBED_LOW_MIN..BIDI_EMBED_LOW_MAX) return
        delegate.write(UTF8_LEAD_E2)
        delegate.write(UTF8_MID_80)
        handleNormal(v)
    }

    private fun handleUtf8E281(v: Int) {
        state = State.NORMAL
        if (v in BIDI_ISOLATE_LOW_MIN..BIDI_ISOLATE_LOW_MAX) return
        delegate.write(UTF8_LEAD_E2)
        delegate.write(UTF8_MID_81)
        handleNormal(v)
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
                // Final byte of CSI sequence: allow only 7-bit SGR color sequences (`...m`) with safe params.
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
        state =
            when (v) {
                '\\'.code -> State.NORMAL
                0x1B -> State.OSC_ESC
                else -> State.OSC
            }
    }

    private fun handleC1Osc(v: Int) {
        when (v) {
            0x07 -> state = State.NORMAL
            0x1B -> state = State.C1_OSC_ESC
            UTF8_LEAD_C2 -> state = State.C1_OSC_C2
            else -> Unit
        }
    }

    private fun handleC1OscEsc(v: Int) {
        state =
            when (v) {
                '\\'.code -> State.NORMAL
                0x1B -> State.C1_OSC_ESC
                UTF8_LEAD_C2 -> State.C1_OSC_C2
                else -> State.C1_OSC
            }
    }

    private fun handleC1OscC2(v: Int) {
        state =
            when (v) {
                C1_ST_LOW -> State.NORMAL
                0x07 -> State.NORMAL
                0x1B -> State.C1_OSC_ESC
                UTF8_LEAD_C2 -> State.C1_OSC_C2
                else -> State.C1_OSC
            }
    }

    private companion object {
        const val MAX_CSI_PARAMS = 64
        const val UTF8_LEAD_C2 = 0xC2
        const val UTF8_LEAD_E2 = 0xE2
        const val UTF8_MID_80 = 0x80
        const val UTF8_MID_81 = 0x81
        const val C1_LOW_MIN = 0x80
        const val C1_LOW_MAX = 0x9F
        const val C1_CSI_LOW = 0x9B
        const val C1_ST_LOW = 0x9C
        const val C1_OSC_LOW = 0x9D
        const val BIDI_EMBED_LOW_MIN = 0xAA
        const val BIDI_EMBED_LOW_MAX = 0xAE
        const val BIDI_ISOLATE_LOW_MIN = 0xA6
        const val BIDI_ISOLATE_LOW_MAX = 0xA9
    }
}

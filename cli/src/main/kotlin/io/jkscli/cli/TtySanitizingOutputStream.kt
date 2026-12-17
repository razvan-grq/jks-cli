package io.jkscli.cli

import io.jkscli.core.model.Spec
import java.io.OutputStream

/**
 * Streaming byte filter used ONLY when `run log` writes directly to an interactive TTY (`IO-01`, `CLI-06`).
 * Preserves UTF-8 bytes, `\t`, `\n`, `\r`, and ANSI SGR color sequences (`ESC [ <digits/;> m`),
 * while stripping OSC sequences (`ESC ] ... BEL/ST`), other CSI/ESC sequences, BEL, and C0 controls.
 * Pipes and `-o` file writes bypass this stream completely and remain 100% byte-exact.
 */
@Spec("IO-01", "CLI-06")
internal class TtySanitizingOutputStream(
    private val delegate: OutputStream,
) : OutputStream() {
    private enum class State { NORMAL, ESC, CSI, OSC, OSC_ESC }

    private var state: State = State.NORMAL
    private val csiBuf = StringBuilder()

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

    override fun flush() {
        delegate.flush()
    }

    private fun handleNormal(v: Int) {
        when {
            v == 0x1B -> state = State.ESC
            v == '\t'.code || v == '\n'.code || v == '\r'.code || v >= 0x20 && v != 0x7F -> delegate.write(v)
            else -> Unit // Drop C0 control bytes (including BEL 0x07) and DEL on interactive TTY.
        }
    }

    private fun handleEsc(v: Int) {
        when (v) {
            '['.code -> {
                csiBuf.setLength(0)
                state = State.CSI
            }
            ']'.code -> state = State.OSC
            else -> state = State.NORMAL
        }
    }

    private fun handleCsi(v: Int) {
        if (v in 0x40..0x7E) {
            // Final byte of CSI sequence: allow only SGR color sequences (`...m`) with safe params.
            if (v == 'm'.code && csiBuf.all { it in '0'..'9' || it == ';' }) {
                delegate.write(0x1B)
                delegate.write('['.code)
                for (ch in csiBuf) {
                    delegate.write(ch.code)
                }
                delegate.write('m'.code)
            }
            csiBuf.setLength(0)
            state = State.NORMAL
        } else if (csiBuf.length < 64) {
            csiBuf.append(v.toChar())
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
}

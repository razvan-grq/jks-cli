package io.jnkscli.cli

import io.jnkscli.core.model.Spec
import io.jnkscli.core.text.AsciiTables

/**
 * String-level sanitizer for single-line human output cells that hold untrusted Jenkins metadata
 * (job/branch names, PR/MR titles, causes, queue reasons) (`CLI-06`). Safe for any single-line human value,
 * e.g. `run view` key/value lines, not only table cells.
 *
 * Works per Unicode code point in two composed stages:
 * 1. [SequenceStage] reproduces the 7-bit grammar of [TtySanitizingOutputStream] exactly: `ESC [` CSI up to a final
 *    byte `0x40..0x7E`, `ESC ]` OSC up to `BEL` or `ESC \`, and any other `ESC x` pair. Unlike the stream it also
 *    drops SGR, because in cells colour comes only from [AlignedTableFormatter], never from Jenkins.
 * 2. [CellStage] strips 8-bit C1 CSI (`U+009B` up to a final `0x40..0x7E`) and C1 OSC (`U+009D` up to `BEL`,
 *    `ESC \` or `U+009C`), every other C0/C1 control, `DEL`, lone surrogates, and bidi embedding/override/isolate
 *    controls (`U+202A..U+202E`, `U+2066..U+2069`) so a hostile title cannot visually reorder the rest of a row.
 *    Each run of `\t`/`\r`/`\n` becomes a single space.
 *
 * Because stage 1 consumes exactly what the stream consumes, every code point emitted here is also emitted by the
 * stream (reading `\t`/`\r`/`\n` as spaces): the cell sanitizer strips at least everything the stream strips.
 * For the same reason `U+009C` does not end a 7-bit `ESC ]` OSC here, just as it does not in the stream.
 * Printable Unicode (including astral code points and ZWJ sequences) is kept intact, and the result is not trimmed.
 */
@Spec("CLI-06")
internal object TerminalSanitizer {
    private const val ESC = 0x1B
    private const val BEL = 0x07
    private const val DEL = 0x7F
    private const val C1_CSI = 0x9B
    private const val C1_ST = 0x9C
    private const val C1_OSC = 0x9D
    private val CSI_FINAL = 0x40..0x7E
    private val C1_RANGE = 0x80..0x9F
    private val SURROGATES = 0xD800..0xDFFF
    private val BIDI_EMBEDDING = 0x202A..0x202E
    private val BIDI_ISOLATE = 0x2066..0x2069

    /** Returns [raw] with every terminal control sequence and control character removed (see class KDoc). */
    fun sanitizeCell(raw: String): String {
        if (AsciiTables.isPrintableAscii(raw)) return raw
        val out = StringBuilder(raw.length)
        val cell = CellStage(out)
        val sequences = SequenceStage(cell::accept)
        var i = 0
        while (i < raw.length) {
            val cp = raw.codePointAt(i)
            sequences.accept(cp)
            i += Character.charCount(cp)
        }
        return out.toString()
    }

    private fun isDropped(cp: Int): Boolean =
        cp < 0x20 || cp == DEL || cp in C1_RANGE || cp in SURROGATES || cp in BIDI_EMBEDDING || cp in BIDI_ISOLATE

    /** Stage 1: the [TtySanitizingOutputStream] state machine, forwarding what it would print (minus SGR). */
    private class SequenceStage(
        private val forward: (Int) -> Unit,
    ) {
        private enum class State { NORMAL, ESC, CSI, OSC, OSC_ESC }

        private var state: State = State.NORMAL

        fun accept(cp: Int) {
            state =
                when (state) {
                    State.NORMAL -> onNormal(cp)
                    State.ESC -> onEsc(cp)
                    State.CSI -> if (cp in CSI_FINAL) State.NORMAL else State.CSI
                    State.OSC -> onOsc(cp)
                    State.OSC_ESC ->
                        when (cp) {
                            '\\'.code -> State.NORMAL
                            ESC -> State.OSC_ESC
                            else -> State.OSC
                        }
                }
        }

        private fun onNormal(cp: Int): State {
            if (cp == ESC) return State.ESC
            // CLI-06: C0/DEL/C1 are forwarded rather than dropped here so stage 2 can end a C1 OSC on BEL; it drops them.
            forward(cp)
            return State.NORMAL
        }

        private fun onEsc(cp: Int): State =
            when (cp) {
                '['.code -> State.CSI
                ']'.code -> State.OSC
                '\\'.code -> {
                    // 7-bit ST outside OSC: dropped by the stream; forwarded as 8-bit ST so a C1 OSC can end on it.
                    forward(C1_ST)
                    State.NORMAL
                }
                else -> State.NORMAL
            }

        private fun onOsc(cp: Int): State =
            when (cp) {
                BEL -> State.NORMAL
                ESC -> State.OSC_ESC
                else -> State.OSC
            }
    }

    /** Stage 2: 8-bit C1 sequences, remaining controls, bidi controls and line-break normalisation. */
    private class CellStage(
        private val out: StringBuilder,
    ) {
        private enum class State { NORMAL, C1_CSI, C1_OSC }

        private var state: State = State.NORMAL
        private var lastWasBreak: Boolean = false

        fun accept(cp: Int) {
            state =
                when (state) {
                    State.NORMAL -> onNormal(cp)
                    State.C1_CSI -> if (cp in CSI_FINAL) State.NORMAL else State.C1_CSI
                    State.C1_OSC -> if (cp == BEL || cp == C1_ST) State.NORMAL else State.C1_OSC
                }
        }

        private fun onNormal(cp: Int): State =
            when (cp) {
                C1_CSI -> State.C1_CSI
                C1_OSC -> State.C1_OSC
                else -> {
                    write(cp)
                    State.NORMAL
                }
            }

        private fun write(cp: Int) {
            when {
                cp == '\t'.code || cp == '\n'.code || cp == '\r'.code -> writeBreak()
                isDropped(cp) -> Unit
                else -> {
                    out.appendCodePoint(cp)
                    lastWasBreak = false
                }
            }
        }

        private fun writeBreak() {
            if (!lastWasBreak) {
                out.append(' ')
                lastWasBreak = true
            }
        }
    }
}

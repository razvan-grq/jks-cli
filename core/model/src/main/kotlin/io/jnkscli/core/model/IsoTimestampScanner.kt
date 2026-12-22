package io.jnkscli.core.model

import kotlin.time.Instant

/**
 * Single-pass, allocation-light ISO-8601 Jenkins Timestamper line scanner (`COMMANDS-05`).
 *
 * Accepts both bracketed (`[2026-12-16T06:21:47.434Z] ...`) and unbracketed
 * (`2026-12-17T14:02:27.471Z  ...`) prefixes without regex or `DateTimeFormatter`.
 */
@Spec("COMMANDS-05")
internal object IsoTimestampScanner {
    fun parseTimestampedLine(line: String): Pair<Instant, String>? {
        val bracketed = line.isNotEmpty() && line[0] == '['
        val tsStart = if (bracketed) 1 else 0
        val (instant, afterTs) = parseIsoInstantAt(line, tsStart) ?: return null
        val bodyStart = findBodyStart(line, afterTs, bracketed) ?: return null
        return instant to line.substring(bodyStart)
    }

    private fun findBodyStart(
        line: String,
        afterTs: Int,
        bracketed: Boolean,
    ): Int? =
        if (bracketed) {
            findBracketedBodyStart(line, afterTs)
        } else {
            findUnbracketedBodyStart(line, afterTs)
        }

    private fun findBracketedBodyStart(
        line: String,
        afterTs: Int,
    ): Int? {
        if (afterTs >= line.length || line[afterTs] != ']') return null
        val afterBracket = afterTs + 1
        val hasTrailingSpace = afterBracket < line.length && line[afterBracket].isWhitespace()
        return if (hasTrailingSpace) afterBracket + 1 else afterBracket
    }

    private fun findUnbracketedBodyStart(
        line: String,
        afterTs: Int,
    ): Int? {
        var pos = afterTs
        while (pos < line.length && line[pos].isWhitespace()) pos++
        return if (pos > afterTs) pos else null
    }

    /**
     * Parses `YYYY-MM-DDTHH:MM:SS(.frac)?(Z|[+-]HH:?MM)` starting at [start],
     * returning `(Instant, nextIndex)` or `null` on mismatch or invalid calendar date.
     */
    private fun parseIsoInstantAt(
        s: String,
        start: Int,
    ): Pair<Instant, Int>? {
        if (!hasIsoDateTimeSeparators(s, start)) return null
        val afterFrac = scanOptionalFraction(s, start + 19) ?: return null
        val afterOffset = scanZoneOffset(s, afterFrac) ?: return null
        val isoText =
            if (afterOffset - afterFrac == 5) {
                // Normalize colonless ISO-8601 offset (`+0200` -> `+02:00`) for `kotlin.time.Instant.parseOrNull`.
                "${s.substring(start, afterFrac + 3)}:${s.substring(afterFrac + 3, afterOffset)}"
            } else {
                s.substring(start, afterOffset)
            }
        val instant = Instant.parseOrNull(isoText) ?: return null
        return instant to afterOffset
    }

    private fun hasIsoDateTimeSeparators(
        s: String,
        start: Int,
    ): Boolean {
        // Minimum length: `YYYY-MM-DDTHH:MM:SSZ` = 20 chars
        if (start + 20 > s.length) return false
        val dateSepsOk = s[start + 4] == '-' && s[start + 7] == '-' && s[start + 10] == 'T'
        val timeSepsOk = s[start + 13] == ':' && s[start + 16] == ':'
        return dateSepsOk && timeSepsOk
    }

    private fun scanOptionalFraction(
        s: String,
        pos: Int,
    ): Int? {
        if (pos >= s.length || s[pos] != '.') return pos
        var i = pos + 1
        val digitStart = i
        while (i < s.length && s[i] in '0'..'9') i++
        return if (i == digitStart) null else i
    }

    private fun scanZoneOffset(
        s: String,
        pos: Int,
    ): Int? {
        if (pos >= s.length) return null
        return when (s[pos]) {
            'Z' -> pos + 1
            '+', '-' -> scanNumericOffset(s, pos + 1)
            else -> null
        }
    }

    private fun scanNumericOffset(
        s: String,
        pos: Int,
    ): Int? {
        if (!hasTwoDigits(s, pos)) return null
        var next = pos + 2
        if (next < s.length && s[next] == ':') next++
        return if (hasTwoDigits(s, next)) next + 2 else null
    }

    private fun hasTwoDigits(
        s: String,
        pos: Int,
    ): Boolean = pos + 2 <= s.length && s[pos] in '0'..'9' && s[pos + 1] in '0'..'9'
}

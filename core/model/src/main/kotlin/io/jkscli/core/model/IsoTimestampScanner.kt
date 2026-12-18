package io.jkscli.core.model

import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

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
        val year = parseDigits(s, start, 4)
        val month = parseDigits(s, start + 5, 2)
        val day = parseDigits(s, start + 8, 2)
        val hour = parseDigits(s, start + 11, 2)
        val minute = parseDigits(s, start + 14, 2)
        val second = parseDigits(s, start + 17, 2)
        if ((year or month or day or hour or minute or second) < 0) return null

        val (nanos, afterFrac) = parseFractionalNanos(s, start + 19) ?: return null
        val (offsetSeconds, afterOffset) = parseZoneOffsetSeconds(s, afterFrac) ?: return null

        val instant =
            try {
                LocalDate.of(year, month, day)
                    .atTime(hour, minute, second, nanos)
                    .toInstant(ZoneOffset.ofTotalSeconds(offsetSeconds))
            } catch (_: DateTimeException) {
                return null
            }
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

    private fun parseFractionalNanos(
        s: String,
        pos: Int,
    ): Pair<Int, Int>? {
        if (pos >= s.length || s[pos] != '.') return 0 to pos
        var i = pos + 1
        val digitStart = i
        var nanos = 0
        var scale = 100_000_000
        while (i < s.length && s[i] in '0'..'9') {
            if (scale > 0) {
                nanos += (s[i] - '0') * scale
                scale /= 10
            }
            i++
        }
        return if (i == digitStart) null else nanos to i
    }

    private fun parseZoneOffsetSeconds(
        s: String,
        pos: Int,
    ): Pair<Int, Int>? {
        if (pos >= s.length) return null
        return when (val ch = s[pos]) {
            'Z' -> 0 to (pos + 1)
            '+', '-' -> parseNumericOffset(s, pos + 1, sign = if (ch == '+') 1 else -1)
            else -> null
        }
    }

    private fun parseNumericOffset(
        s: String,
        pos: Int,
        sign: Int,
    ): Pair<Int, Int>? {
        val hours = parseDigits(s, pos, 2)
        if (hours < 0 || hours > 18) return null
        var next = pos + 2
        if (next < s.length && s[next] == ':') next++
        val minutes = parseDigits(s, next, 2)
        if (minutes < 0 || minutes > 59) return null
        val totalSeconds = sign * (hours * 3600 + minutes * 60)
        if (totalSeconds < -64800 || totalSeconds > 64800) return null
        return totalSeconds to (next + 2)
    }

    private fun parseDigits(
        s: String,
        start: Int,
        count: Int,
    ): Int {
        if (start + count > s.length) return -1
        var value = 0
        for (i in start until start + count) {
            val d = s[i] - '0'
            if (d < 0 || d > 9) return -1
            value = value * 10 + d
        }
        return value
    }
}

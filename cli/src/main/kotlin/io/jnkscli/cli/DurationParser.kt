package io.jnkscli.cli

import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.UsageException

/**
 * Parses and formats compact human durations (e.g. `20s`, `5m`, `1m30s`, `2h`, `500ms`).
 */
@Spec("COMMANDS-06")
object DurationParser {
    fun parseMillis(raw: String): Long {
        val total = parseNonNegativeMillis(raw)
        if (total <= 0L) {
            throw UsageException("Duration must be greater than zero, got '$raw'")
        }
        return total
    }

    fun parseNonNegativeMillis(raw: String): Long {
        var start = 0
        var end = raw.length
        while (start < end && raw[start].isWhitespace()) start++
        while (end > start && raw[end - 1].isWhitespace()) end--
        if (start == end) {
            throw UsageException("Duration cannot be empty")
        }

        var i = start
        var total = 0L
        while (i < end) {
            val (amount, afterDigits) = parseAmount(raw, i, end)
            val (multiplier, afterUnit) = parseUnit(raw, afterDigits, end)
            total = addScaled(total, amount, multiplier, raw)
            i = afterUnit
        }
        return total
    }

    private fun parseAmount(
        raw: String,
        start: Int,
        end: Int,
    ): Pair<Long, Int> {
        var i = start
        var amount = 0L
        while (i < end && raw[i] in '0'..'9') {
            val digit = (raw[i] - '0').toLong()
            amount =
                try {
                    Math.addExact(Math.multiplyExact(amount, 10L), digit)
                } catch (e: ArithmeticException) {
                    throw UsageException("Duration '$raw' is out of range", e)
                }
            i++
        }
        if (i == start || i == end) {
            throw invalidDuration(raw)
        }
        return amount to i
    }

    private fun parseUnit(
        raw: String,
        start: Int,
        end: Int,
    ): Pair<Long, Int> {
        val c1 = raw[start].lowercaseChar()
        return when {
            c1 == 'm' && start + 1 < end && raw[start + 1].lowercaseChar() == 's' -> 1L to (start + 2)
            c1 == 'm' -> 60_000L to (start + 1)
            c1 == 's' -> 1_000L to (start + 1)
            c1 == 'h' -> 3_600_000L to (start + 1)
            else -> throw invalidDuration(raw)
        }
    }

    private fun addScaled(
        total: Long,
        amount: Long,
        multiplier: Long,
        raw: String,
    ): Long =
        try {
            Math.addExact(total, Math.multiplyExact(amount, multiplier))
        } catch (e: ArithmeticException) {
            throw UsageException("Duration '$raw' is out of range", e)
        }

    private fun invalidDuration(raw: String): UsageException =
        UsageException(
            "Invalid duration '$raw': expected combinations like '20s', '5m', '1m30s', or '1h'",
        )

    /**
     * Computes `nowMillis + timeoutMillis` with saturation at [Long.MAX_VALUE] so very large timeouts
     * never wrap around into an immediate past deadline (`COMMANDS-06`).
     */
    fun computeDeadlineMillis(
        nowMillis: Long,
        timeoutMillis: Long,
    ): Long =
        if (Long.MAX_VALUE - nowMillis < timeoutMillis) {
            Long.MAX_VALUE
        } else {
            nowMillis + timeoutMillis
        }

    fun formatMillis(millis: Long?): String {
        if (millis == null) return "-"
        if (millis < 1_000L) return "${millis}ms"
        val totalSeconds = millis / 1_000L
        val hours = totalSeconds / 3_600L
        val minutes = (totalSeconds % 3_600L) / 60L
        val seconds = totalSeconds % 60L
        return buildString {
            if (hours > 0) append(hours).append("h ")
            if (minutes > 0 || hours > 0) append(minutes).append("m ")
            append(seconds).append('s')
        }
    }
}

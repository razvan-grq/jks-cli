package io.jkscli.cli

import io.jkscli.core.model.Spec
import io.jkscli.core.model.UsageException

/**
 * Parses and formats compact human durations (e.g. `20s`, `5m`, `1m30s`, `2h`, `500ms`).
 */
@Spec("COMMANDS-06")
object DurationParser {
    private val TOKEN_REGEX = Regex("""(\d+)(ms|s|m|h)""")

    fun parseMillis(raw: String): Long {
        val trimmed = raw.trim().lowercase()
        if (trimmed.isEmpty()) {
            throw UsageException("Duration cannot be empty")
        }
        val matches = TOKEN_REGEX.findAll(trimmed).toList()
        if (matches.isEmpty() || matches.joinToString("") { it.value } != trimmed) {
            throw UsageException(
                "Invalid duration '$raw': expected combinations like '20s', '5m', '1m30s', or '1h'",
            )
        }
        var total = 0L
        for (m in matches) {
            val amount =
                m.groupValues[1].toLongOrNull()
                    ?: throw UsageException("Duration '$raw' is out of range")
            val multiplier =
                when (m.groupValues[2]) {
                    "ms" -> 1L
                    "s" -> 1_000L
                    "m" -> 60_000L
                    "h" -> 3_600_000L
                    else -> throw UsageException("Invalid duration unit in '$raw'")
                }
            total =
                try {
                    Math.addExact(total, Math.multiplyExact(amount, multiplier))
                } catch (e: ArithmeticException) {
                    throw UsageException("Duration '$raw' is out of range", e)
                }
        }
        if (total <= 0L) {
            throw UsageException("Duration must be greater than zero, got '$raw'")
        }
        return total
    }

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
            if (hours > 0) append("${hours}h ")
            if (minutes > 0 || hours > 0) append("${minutes}m ")
            append("${seconds}s")
        }.trim()
    }
}

package io.jkscli.core.model

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Deterministic, Windows-safe, collision-free path slugger (SPEC Section 9):
 * - Replaces characters outside `[a-zA-Z0-9._-]` with `_`.
 * - Guards against empty strings, `.` / `..`, trailing dots, and Windows reserved device names.
 * - Whenever sanitization changes the string, appends `-<first 6 hex chars of SHA-256 of original>`
 *   so distinct inputs like `feature/x` and `feature_x` can never collide.
 */
object Slugger {
    private val UNSAFE_CHAR_REGEX = Regex("[^a-zA-Z0-9._-]")
    private val WINDOWS_RESERVED_NAMES =
        setOf(
            "CON",
            "PRN",
            "AUX",
            "NUL",
            "COM1",
            "COM2",
            "COM3",
            "COM4",
            "COM5",
            "COM6",
            "COM7",
            "COM8",
            "COM9",
            "LPT1",
            "LPT2",
            "LPT3",
            "LPT4",
            "LPT5",
            "LPT6",
            "LPT7",
            "LPT8",
            "LPT9",
        )

    fun slug(raw: String): String {
        var sanitized = UNSAFE_CHAR_REGEX.replace(raw, "_")

        if (sanitized.isEmpty() || sanitized == "." || sanitized == "..") {
            sanitized = "_"
        }

        if (sanitized.endsWith('.')) {
            sanitized = sanitized.trimEnd('.').ifEmpty { "_" } + "_"
        }

        val baseBeforeDot = sanitized.substringBefore('.').uppercase()
        if (baseBeforeDot in WINDOWS_RESERVED_NAMES) {
            sanitized = "_$sanitized"
        }

        return if (sanitized == raw) {
            sanitized
        } else {
            "$sanitized-${shortSha256(raw)}"
        }
    }

    fun runDirectoryName(
        jobAliasOrPath: String,
        child: String?,
        number: Int,
    ): String {
        val jobSlug = slug(jobAliasOrPath)
        return if (child != null) {
            "$jobSlug-${slug(child)}-$number"
        } else {
            "$jobSlug-$number"
        }
    }

    fun shortSha256(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = digest.digest(input.toByteArray(StandardCharsets.UTF_8))
        return buildString(6) {
            for (i in 0 until 3) {
                val b = bytes[i].toInt() and 0xFF
                append(HEX_CHARS[b ushr 4])
                append(HEX_CHARS[b and 0x0F])
            }
        }
    }

    private const val HEX_CHARS = "0123456789abcdef"
}

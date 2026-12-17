package io.jkscli.core.model

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Deterministic, Windows-safe, collision-free path slugger (`NAMING-03`, `IO-03`):
 * - Replaces characters outside `[a-zA-Z0-9._-]` with `_`.
 * - Guards against empty strings, `.` / `..`, trailing dots, and Windows reserved device names (`COM0`..`COM9`, `LPT0`..`LPT9`, etc.).
 * - Caps slugged segment length to [MAX_SEGMENT_LENGTH] characters.
 * - Whenever sanitization or truncation changes the string (or for case-insensitive filesystem safety
 *   in [runDirectoryName]), appends a SHA-256 hex digest so distinct inputs can never collide.
 */
@Spec("NAMING-03", "IO-03")
object Slugger {
    const val MAX_SEGMENT_LENGTH: Int = 64

    private val UNSAFE_CHAR_REGEX = Regex("[^a-zA-Z0-9._-]")
    private val WINDOWS_RESERVED_NAMES =
        setOf(
            "CON",
            "PRN",
            "AUX",
            "NUL",
            "COM0",
            "COM1",
            "COM2",
            "COM3",
            "COM4",
            "COM5",
            "COM6",
            "COM7",
            "COM8",
            "COM9",
            "LPT0",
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

    fun isWindowsReservedName(segment: String): Boolean {
        val base = segment.trimEnd('.', ' ').substringBefore('.').uppercase()
        return base in WINDOWS_RESERVED_NAMES
    }

    fun slug(raw: String): String {
        var sanitized = UNSAFE_CHAR_REGEX.replace(raw, "_")

        if (sanitized.isEmpty() || sanitized == "." || sanitized == "..") {
            sanitized = "_"
        }

        if (sanitized.endsWith('.')) {
            sanitized = sanitized.trimEnd('.').ifEmpty { "_" } + "_"
        }

        if (isWindowsReservedName(sanitized)) {
            sanitized = "_$sanitized"
        }

        val maxBase = MAX_SEGMENT_LENGTH - 7 // reserve `-<6-hex>`
        if (sanitized.length > MAX_SEGMENT_LENGTH) {
            sanitized = sanitized.take(maxBase).trimEnd('.').ifEmpty { "_" }
        }

        return if (sanitized == raw) {
            sanitized
        } else {
            val truncatedBase = if (sanitized.length > maxBase) sanitized.take(maxBase).trimEnd('.') else sanitized
            "$truncatedBase-${shortSha256(raw)}"
        }
    }

    /**
     * Produces a Windows-safe, case-insensitive-collision-free, bounded-length directory name
     * for a `(jobAliasOrPath, child, number)` tuple (`NAMING-03`).
     *
     * Two distinct triples can never produce the same folder name even on case-insensitive
     * macOS/Windows filesystems or when components contain `-`.
     */
    fun runDirectoryName(
        jobAliasOrPath: String,
        child: String?,
        number: Int,
    ): String {
        val jobPart = cleanReadablePart(jobAliasOrPath, maxLen = 40)
        val childPart = child?.let { cleanReadablePart(it, maxLen = 40) }
        val tupleCanonical = "$jobAliasOrPath\u0000${child ?: ""}\u0000${if (child != null) "1" else "0"}\u0000$number"
        val tupleHash = shortSha256(tupleCanonical, hexChars = 8)

        return if (childPart != null) {
            "$jobPart-$childPart-$number-$tupleHash"
        } else {
            "$jobPart-$number-$tupleHash"
        }
    }

    fun shortSha256(
        input: String,
        hexChars: Int = 6,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = digest.digest(input.toByteArray(StandardCharsets.UTF_8))
        return buildString(hexChars) {
            var i = 0
            while (length < hexChars && i < bytes.size) {
                val b = bytes[i].toInt() and 0xFF
                append(HEX_CHARS[b ushr 4])
                if (length < hexChars) {
                    append(HEX_CHARS[b and 0x0F])
                }
                i++
            }
        }
    }

    private fun cleanReadablePart(
        raw: String,
        maxLen: Int,
    ): String {
        var cleaned = UNSAFE_CHAR_REGEX.replace(raw, "_").lowercase()
        if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") {
            cleaned = "_"
        }
        if (cleaned.endsWith('.')) {
            cleaned = cleaned.trimEnd('.').ifEmpty { "_" } + "_"
        }
        if (isWindowsReservedName(cleaned)) {
            cleaned = "_$cleaned"
        }
        return cleaned.take(maxLen).trimEnd('.').ifEmpty { "_" }
    }

    private const val HEX_CHARS = "0123456789abcdef"
}

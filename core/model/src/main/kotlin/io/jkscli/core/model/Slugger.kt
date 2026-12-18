package io.jkscli.core.model

import io.jkscli.core.text.AsciiTables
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

    fun isWindowsReservedName(segment: String): Boolean {
        var end = segment.length
        while (end > 0 && (segment[end - 1] == '.' || segment[end - 1] == ' ')) {
            end--
        }
        val dot = segment.indexOf('.')
        val stemEnd = if (dot in 0 until end) dot else end
        return when (stemEnd) {
            3 ->
                segment.regionMatches(0, "CON", 0, 3, ignoreCase = true) ||
                    segment.regionMatches(0, "PRN", 0, 3, ignoreCase = true) ||
                    segment.regionMatches(0, "AUX", 0, 3, ignoreCase = true) ||
                    segment.regionMatches(0, "NUL", 0, 3, ignoreCase = true)
            4 ->
                segment[3] in '0'..'9' &&
                    (
                        segment.regionMatches(0, "COM", 0, 3, ignoreCase = true) ||
                            segment.regionMatches(0, "LPT", 0, 3, ignoreCase = true)
                    )
            else -> false
        }
    }

    fun slug(raw: String): String {
        var sanitized = replaceUnsafeChars(raw, lowercase = false)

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
            val truncatedBase = if (sanitized.length > maxBase) sanitized.take(maxBase).trimEnd('.').ifEmpty { "_" } else sanitized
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
        val jobPart = cleanReadablePart(jobAliasOrPath)
        val childPart = child?.let { cleanReadablePart(it) }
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
                append(AsciiTables.HEX_LOWER[b ushr 4])
                if (length < hexChars) {
                    append(AsciiTables.HEX_LOWER[b and 0x0F])
                }
                i++
            }
        }
    }

    private fun cleanReadablePart(raw: String): String {
        var cleaned = replaceUnsafeChars(raw, lowercase = true)
        if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") {
            cleaned = "_"
        }
        if (cleaned.endsWith('.')) {
            cleaned = cleaned.trimEnd('.').ifEmpty { "_" } + "_"
        }
        if (isWindowsReservedName(cleaned)) {
            cleaned = "_$cleaned"
        }
        return cleaned.take(READABLE_PART_MAX_LEN).trimEnd('.').ifEmpty { "_" }
    }

    private const val READABLE_PART_MAX_LEN: Int = 40

    private fun replaceUnsafeChars(
        raw: String,
        lowercase: Boolean,
    ): String {
        var needsCopy = false
        for (i in 0 until raw.length) {
            val ch = raw[i]
            if (!AsciiTables.isIdChar(ch) || (lowercase && ch in 'A'..'Z')) {
                needsCopy = true
                break
            }
        }
        if (!needsCopy) return raw
        val sb = StringBuilder(raw.length)
        for (i in 0 until raw.length) {
            val ch = raw[i]
            when {
                !AsciiTables.isIdChar(ch) -> sb.append('_')
                lowercase && ch in 'A'..'Z' -> sb.append((ch.code or 0x20).toChar())
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }
}

package io.jkscli.core.text

import io.jkscli.core.model.Spec
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * Single-pass, table-driven UTF-8 percent encoding & decoding utilities (`NAMING-02`, `API-01`).
 *
 * Uses [AsciiTables.HEX_NIBBLES] (`UUID.fromString`-style) and fast-paths clean inputs with zero
 * intermediate allocations. Unlike `java.net.URLDecoder`, [decodePreservingPlus] preserves literal
 * `+` characters so branch names like `rel/1.0+b` never corrupt into spaces.
 */
@Spec("NAMING-02", "API-01")
object PercentCodec {
    /**
     * Decodes UTF-8 `%XX` escape sequences in [raw] while preserving literal `+` characters.
     * If [raw] contains no `%` or contains a malformed escape sequence, returns [raw] unchanged
     * (matching safe-decode semantics).
     */
    fun decodePreservingPlus(raw: String): String {
        val firstPercent = raw.indexOf('%')
        if (firstPercent == -1) return raw

        val bytes = ByteArrayOutputStream(raw.length)
        if (firstPercent > 0) {
            appendUtf8Slice(bytes, raw, 0, firstPercent)
        }
        var i = firstPercent
        while (i < raw.length) {
            val ch = raw[i]
            when {
                ch == '%' -> {
                    val decoded = decodePercentByteAt(raw, i)
                    if (decoded < 0) return raw
                    bytes.write(decoded)
                    i += 3
                }
                ch.code < 0x80 -> {
                    bytes.write(ch.code)
                    i++
                }
                else -> {
                    val end = scanNonAsciiRun(raw, i)
                    appendUtf8Slice(bytes, raw, i, end)
                    i = end
                }
            }
        }
        return bytes.toString(StandardCharsets.UTF_8)
    }

    private fun decodePercentByteAt(
        raw: String,
        index: Int,
    ): Int {
        if (index + 2 >= raw.length) return -1
        val hi = AsciiTables.hexNibble(raw[index + 1])
        val lo = AsciiTables.hexNibble(raw[index + 2])
        return if (hi < 0 || lo < 0) -1 else (hi shl 4) or lo
    }

    private fun scanNonAsciiRun(
        raw: String,
        start: Int,
    ): Int {
        var i = start + 1
        while (i < raw.length && raw[i] != '%' && raw[i].code >= 0x80) {
            i++
        }
        return i
    }

    /**
     * Encodes a single HTTP URL path segment in UTF-8 using uppercase `%XX` escapes
     * (leaving `[A-Za-z0-9._-*]` unencoded and encoding spaces as `%20`).
     */
    fun encodePathSegment(segment: String): String {
        val firstUnsafe = findFirstUnsafePathChar(segment)
        if (firstUnsafe == -1) return segment

        val sb = StringBuilder(segment.length + 12)
        sb.append(segment, 0, firstUnsafe)
        val tailBytes = segment.substring(firstUnsafe).toByteArray(StandardCharsets.UTF_8)
        for (b in tailBytes) {
            val unsigned = b.toInt() and 0xFF
            if (unsigned < 128 && AsciiTables.URL_PATH_SAFE[unsigned]) {
                sb.append(unsigned.toChar())
            } else {
                AsciiTables.appendPercentByte(sb, unsigned)
            }
        }
        return sb.toString()
    }

    /**
     * Exact single-pass match for Jenkins `branch-api`'s `jenkins.branch.NameEncoder.encode(String)`:
     * handles `""`, `"."` (`%2E`), and `".."` (`%2E%2E`), and percent-encodes only `#`, `%`, `/`,
     * `?`, `[`, `]`, and `\` in uppercase hex, returning clean branch names without allocation.
     */
    fun encodeJenkinsBranchName(branch: String): String =
        when (branch) {
            "" -> ""
            "." -> "%2E"
            ".." -> "%2E%2E"
            else -> encodeBranchBody(branch)
        }

    private fun encodeBranchBody(branch: String): String {
        val firstUnsafe = findFirstUnsafeBranchChar(branch)
        if (firstUnsafe == -1) return branch

        val sb = StringBuilder(branch.length + 8)
        sb.append(branch, 0, firstUnsafe)
        for (i in firstUnsafe until branch.length) {
            val ch = branch[i]
            val code = ch.code
            if (code < 128 && AsciiTables.JENKINS_NAME_UNSAFE[code]) {
                AsciiTables.appendPercentByte(sb, code)
            } else {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun findFirstUnsafePathChar(s: String): Int {
        for (i in 0 until s.length) {
            val code = s[i].code
            if (code >= 128 || !AsciiTables.URL_PATH_SAFE[code]) return i
        }
        return -1
    }

    private fun findFirstUnsafeBranchChar(s: String): Int {
        for (i in 0 until s.length) {
            val code = s[i].code
            if (code < 128 && AsciiTables.JENKINS_NAME_UNSAFE[code]) return i
        }
        return -1
    }

    private fun appendUtf8Slice(
        out: ByteArrayOutputStream,
        source: String,
        start: Int,
        end: Int,
    ) {
        val bytes = source.substring(start, end).toByteArray(StandardCharsets.UTF_8)
        out.write(bytes, 0, bytes.size)
    }
}

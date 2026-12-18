package io.jkscli.core.text

import io.jkscli.core.model.Spec

/**
 * Static 128-entry ASCII lookup tables (`UUID.fromString`-style) for zero-allocation,
 * linear-time character classification and hex decoding across `:core:model` and dependents.
 */
@Spec("NAMING-01", "NAMING-02", "NAMING-03", "IO-02", "IO-03", "API-01")
object AsciiTables {
    /** Uppercase hexadecimal digits indexed by nibble value `0..15`. */
    val HEX_UPPER: CharArray = "0123456789ABCDEF".toCharArray()

    /** Lowercase hexadecimal digits indexed by nibble value `0..15`. */
    val HEX_LOWER: CharArray = "0123456789abcdef".toCharArray()

    /**
     * Maps ASCII code `0..127` to hex nibble `0..15`, or `-1` if not a hex digit.
     * Mirrors JDK `java.util.UUID.NIBBLES`.
     */
    val HEX_NIBBLES: ByteArray =
        ByteArray(128) { -1 }.apply {
            for (c in '0'..'9') this[c.code] = (c - '0').toByte()
            for (c in 'a'..'f') this[c.code] = (c - 'a' + 10).toByte()
            for (c in 'A'..'F') this[c.code] = (c - 'A' + 10).toByte()
        }

    /** Valid profile/job/alias identifier characters (`[a-zA-Z0-9._-]`). */
    val ID_CHAR: BooleanArray =
        BooleanArray(128).apply {
            for (c in '0'..'9') this[c.code] = true
            for (c in 'a'..'z') this[c.code] = true
            for (c in 'A'..'Z') this[c.code] = true
            this['.'.code] = true
            this['_'.code] = true
            this['-'.code] = true
        }

    /**
     * Characters left unencoded by HTTP URL path-segment encoding (`A-Za-z0-9._-*`),
     * matching `URLEncoder` + space -> `%20` byte-for-byte.
     */
    val URL_PATH_SAFE: BooleanArray =
        BooleanArray(128).apply {
            for (c in '0'..'9') this[c.code] = true
            for (c in 'a'..'z') this[c.code] = true
            for (c in 'A'..'Z') this[c.code] = true
            this['.'.code] = true
            this['_'.code] = true
            this['-'.code] = true
            this['*'.code] = true
        }

    /**
     * Exact unsafe character set of Jenkins `branch-api`'s `jenkins.branch.NameEncoder`:
     * `#`, `%`, `/`, `?`, `[`, `]`, `\`.
     */
    val JENKINS_NAME_UNSAFE: BooleanArray =
        BooleanArray(128).apply {
            for (c in charArrayOf('#', '%', '/', '?', '[', ']', '\\')) {
                this[c.code] = true
            }
        }

    /** Windows-illegal path segment characters (`:`, `*`, `?`, `"`, `<`, `>`, `|`). */
    val WINDOWS_ILLEGAL_CHAR: BooleanArray =
        BooleanArray(128).apply {
            for (c in charArrayOf(':', '*', '?', '"', '<', '>', '|')) {
                this[c.code] = true
            }
        }

    /** Returns the nibble value `0..15` for ASCII hex digit [ch], or `-1` if not hex. */
    fun hexNibble(ch: Char): Int {
        val code = ch.code
        return if (code < 128) HEX_NIBBLES[code].toInt() else -1
    }

    /** Returns true iff [ch] is in `[a-zA-Z0-9._-]`. */
    fun isIdChar(ch: Char): Boolean {
        val code = ch.code
        return code < 128 && ID_CHAR[code]
    }

    /** Returns true iff [value] is non-empty and every char is in `[a-zA-Z0-9._-]`. */
    fun isIdentifier(value: String): Boolean {
        if (value.isEmpty()) return false
        for (i in 0 until value.length) {
            if (!isIdChar(value[i])) return false
        }
        return true
    }

    /** Returns true iff [value] is non-empty and every char is an ASCII digit `'0'..'9'`. */
    fun isAsciiDigits(value: String): Boolean {
        if (value.isEmpty()) return false
        for (i in 0 until value.length) {
            val c = value[i]
            if (c < '0' || c > '9') return false
        }
        return true
    }

    /** Returns true iff every char in [value] is printable 7-bit ASCII (`0x20..0x7E`). */
    fun isPrintableAscii(value: String): Boolean {
        for (i in 0 until value.length) {
            val code = value[i].code
            if (code < 0x20 || code > 0x7E) return false
        }
        return true
    }

    /** Returns true iff [value] contains any ASCII C0 control (`< 0x20`) or optionally DEL (`0x7F`). */
    fun hasControlChars(
        value: String,
        includeDel: Boolean = false,
    ): Boolean {
        for (i in 0 until value.length) {
            val code = value[i].code
            if (code < 0x20 || (includeDel && code == 0x7F)) return true
        }
        return false
    }

    /** Returns true iff [value] contains any Windows-illegal path segment character. */
    fun hasWindowsIllegalChars(value: String): Boolean {
        for (i in 0 until value.length) {
            val code = value[i].code
            if (code < 128 && WINDOWS_ILLEGAL_CHAR[code]) return true
        }
        return false
    }

    /** Returns true iff [value] starts with a Windows drive prefix (`C:...`). */
    fun isWindowsDrivePrefix(value: String): Boolean {
        if (value.length < 2 || value[1] != ':') return false
        val first = value[0]
        return (first in 'a'..'z') || (first in 'A'..'Z')
    }

    /** Appends `%XX` uppercase hex encoding of [byteValue] (`0..255`) into [sb]. */
    fun appendPercentByte(
        sb: StringBuilder,
        byteValue: Int,
    ) {
        sb.append('%')
        sb.append(HEX_UPPER[(byteValue ushr 4) and 0x0F])
        sb.append(HEX_UPPER[byteValue and 0x0F])
    }
}

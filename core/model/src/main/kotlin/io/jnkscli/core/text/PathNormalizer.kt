package io.jnkscli.core.text

import io.jnkscli.core.model.Spec

/**
 * Allocation-minimal slash-delimited path utilities (`NAMING-02`, `API-01`, `TRIGGER-05`, `IO-02`).
 */
@Spec("NAMING-02", "API-01", "TRIGGER-05", "IO-02")
object PathNormalizer {
    /**
     * Invokes [action] with `(start, end)` indices for each non-empty segment separated by `/`
     * (and optionally `\` when [treatBackslashAsSeparator] is true) without allocating a `List`.
     */
    inline fun forEachSegment(
        raw: String,
        trimSegments: Boolean = false,
        treatBackslashAsSeparator: Boolean = false,
        action: (start: Int, end: Int) -> Unit,
    ) {
        val len = raw.length
        var i = skipSeparators(raw, 0, treatBackslashAsSeparator)
        while (i < len) {
            val segEnd = findSeparator(raw, i, treatBackslashAsSeparator)
            val start = adjustedStart(raw, i, segEnd, trimSegments)
            val end = adjustedEnd(raw, start, segEnd, trimSegments)
            if (start < end) {
                action(start, end)
            }
            i = skipSeparators(raw, segEnd, treatBackslashAsSeparator)
        }
    }

    @PublishedApi
    internal fun adjustedStart(
        raw: String,
        segStart: Int,
        segEnd: Int,
        trimSegments: Boolean,
    ): Int = if (trimSegments) trimStartWhitespace(raw, segStart, segEnd) else segStart

    @PublishedApi
    internal fun adjustedEnd(
        raw: String,
        start: Int,
        segEnd: Int,
        trimSegments: Boolean,
    ): Int = if (trimSegments) trimEndWhitespace(raw, start, segEnd) else segEnd

    @PublishedApi
    internal fun skipSeparators(
        raw: String,
        from: Int,
        treatBackslashAsSeparator: Boolean,
    ): Int {
        var i = from
        while (i < raw.length && isSeparator(raw[i], treatBackslashAsSeparator)) i++
        return i
    }

    @PublishedApi
    internal fun findSeparator(
        raw: String,
        from: Int,
        treatBackslashAsSeparator: Boolean,
    ): Int {
        var i = from
        while (i < raw.length && !isSeparator(raw[i], treatBackslashAsSeparator)) i++
        return i
    }

    @PublishedApi
    internal fun trimStartWhitespace(
        raw: String,
        start: Int,
        end: Int,
    ): Int {
        var i = start
        while (i < end && raw[i].isWhitespace()) i++
        return i
    }

    @PublishedApi
    internal fun trimEndWhitespace(
        raw: String,
        start: Int,
        end: Int,
    ): Int {
        var i = end
        while (i > start && raw[i - 1].isWhitespace()) i--
        return i
    }

    @PublishedApi
    internal fun isSeparator(
        ch: Char,
        treatBackslashAsSeparator: Boolean,
    ): Boolean = ch == '/' || (treatBackslashAsSeparator && ch == '\\')

    /**
     * Normalizes a `/`-delimited logical Jenkins path by collapsing repeated slashes and removing
     * leading/trailing slashes (and whitespace around segments when [trimSegments] is true).
     */
    fun normalizeSlashes(
        raw: String,
        trimSegments: Boolean = true,
    ): String {
        val sb = StringBuilder(raw.length)
        var first = true
        forEachSegment(raw, trimSegments = trimSegments) { start, end ->
            if (!first) sb.append('/')
            sb.append(raw, start, end)
            first = false
        }
        return sb.toString()
    }

    /**
     * Strips a configured Jenkins [contextPathPrefix] (e.g. `/ci`) from [rawPath], requiring a
     * strict segment boundary (`rawPath == prefix` when [allowExactMatch], or `rawPath.startsWith("$prefix/")`).
     * Returns `null` when [contextPathPrefix] is non-empty and [rawPath] lies outside it.
     */
    fun stripContextPathPrefix(
        rawPath: String,
        contextPathPrefix: String,
        allowExactMatch: Boolean = false,
    ): String? {
        if (contextPathPrefix.isEmpty()) return rawPath
        return when {
            rawPath.startsWith("$contextPathPrefix/") -> rawPath.removePrefix(contextPathPrefix)
            allowExactMatch && rawPath == contextPathPrefix -> "/"
            else -> null
        }
    }
}

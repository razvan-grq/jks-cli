package io.jnkscli.jenkins

import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.UsageException
import io.jnkscli.core.model.requireUsage
import io.jnkscli.core.text.PathNormalizer
import io.jnkscli.core.text.PercentCodec

/**
 * Character- and segment-level sanitizer for Jenkins API paths (`API-01`).
 *
 * Rejects full URLs, `//`, `\`, `?`/`#`, control/whitespace characters, matrix `;` parameters,
 * `.`/`..` traversal (raw, once-, or twice-decoded), and once-encoded `%2F` separators while
 * allowing Jenkins's double-encoded multibranch child separator (`%252F`).
 */
@Spec("API-01")
internal object ApiPathSegmentValidator {
    fun validateAndSplit(rawPath: String): Pair<String, List<String>> {
        val trimmed = rawPath.trim()
        validateRawCharacters(trimmed, rawPath)

        val normalized = if (trimmed.startsWith('/')) trimmed else "/$trimmed"
        val segments =
            buildList {
                PathNormalizer.forEachSegment(normalized) { start, end ->
                    val segment = normalized.substring(start, end)
                    validateSegment(segment, rawPath)
                    add(segment)
                }
            }
        requireUsage(segments.isNotEmpty()) {
            "API path '$rawPath' is not an allowlisted read endpoint"
        }
        return normalized to segments
    }

    private fun validateRawCharacters(
        trimmed: String,
        rawPath: String,
    ) {
        requireUsage(trimmed.isNotEmpty()) { "API path cannot be empty" }
        requireUsage("://" !in trimmed && "//" !in trimmed) {
            "Refusing invalid or full URL '$rawPath': pass a clean relative Jenkins path such as '/whoAmI/api/json'"
        }
        requireUsage('\\' !in trimmed) { "Refusing backslash in API path '$rawPath'" }
        requireUsage('?' !in trimmed && '#' !in trimmed) {
            "API path '$rawPath' must not contain '?' or '#'; pass query parameters via --query k=v"
        }
        requireUsage(!hasIllegalWhitespaceOrControl(trimmed)) {
            "API path '$rawPath' contains illegal whitespace or control characters"
        }
    }

    private fun hasIllegalWhitespaceOrControl(value: String): Boolean {
        for (i in 0 until value.length) {
            val ch = value[i]
            if (ch.code < 0x20 || ch.isWhitespace()) return true
        }
        return false
    }

    /**
     * API-01: checks one `/`-delimited segment raw, decoded once (rejecting malformed `%` escapes),
     * and decoded twice (leniently, so trailing malformed `%` cannot mask earlier encoded traversal).
     */
    private fun validateSegment(
        segment: String,
        rawPath: String,
    ) {
        val decodedOnce =
            PercentCodec.decodePreservingPlusOrNull(segment)
                ?: throw UsageException("Refusing malformed percent-encoding in API path '$rawPath' (API-01)")
        val decodedTwice = PercentCodec.decodePreservingPlusLenient(decodedOnce)
        when {
            hasDotOrBackslash(segment) || hasDotOrBackslash(decodedOnce) || hasDotOrBackslash(decodedTwice) ->
                throw UsageException("Refusing path traversal in API path '$rawPath' (API-01)")
            ';' in segment || ';' in decodedOnce || ';' in decodedTwice ->
                throw UsageException("Refusing matrix path parameter ';' in API path '$rawPath' (API-01)")
            '/' in segment || '/' in decodedOnce ->
                throw UsageException("Refusing encoded path separator '%2F' in API path '$rawPath' (API-01)")
            '/' in decodedTwice && hasUnsafeSlashComponent(decodedTwice) ->
                throw UsageException(
                    "Refusing path traversal in double-encoded segment '$segment' of API path '$rawPath' (API-01)",
                )
        }
    }

    private fun hasDotOrBackslash(value: String): Boolean =
        value == "." || value == ".." || '\\' in value

    private fun hasUnsafeSlashComponent(value: String): Boolean {
        var start = 0
        val len = value.length
        while (true) {
            val slash = value.indexOf('/', start)
            val end = if (slash == -1) len else slash
            if (isUnsafeSlice(value, start, end)) return true
            if (slash == -1) return false
            start = slash + 1
        }
    }

    private fun isUnsafeSlice(
        value: String,
        start: Int,
        end: Int,
    ): Boolean =
        when (end - start) {
            0 -> true
            1 -> value[start] == '.'
            2 -> value[start] == '.' && value[start + 1] == '.'
            else -> false
        }
}

package io.jnkscli.core.model

import io.jnkscli.core.text.PathNormalizer
import io.jnkscli.core.text.PercentCodec
import java.net.URI
import java.net.URISyntaxException

/**
 * Parses a pasted Jenkins job URL or logical job path for `jnks init` (`CONFIG-07`, `NAMING-02`).
 * Enforces exact origin equality and segment-boundary context-path matching against the active
 * profile's base URL before any HTTP request is issued.
 */
@Spec("CONFIG-07", "NAMING-02")
object JenkinsJobUrlParser {
    private val NON_ALIAS_CHARS = Regex("[^a-zA-Z0-9._-]+")
    private val REPEATED_DASHES = Regex("-+")

    /**
     * Parses [rawInput] as either a full Jenkins job URL (matching [profileBaseUrl]'s origin and
     * context path) or a relative `/job/...` / logical `Folder/Job` path.
     */
    fun parseForProfile(
        rawInput: String,
        profileBaseUrl: String,
    ): JenkinsJobPath {
        val trimmed = rawInput.trim()
        requireUsage(trimmed.isNotEmpty()) { "Jenkins job URL or path cannot be empty" }
        return when {
            "://" in trimmed -> parseFullJobUrl(trimmed, profileBaseUrl)
            trimmed.startsWith("//") ->
                throw UsageException("Scheme-relative job URLs are not supported; paste a full https:// URL or a relative '/job/...' path.")
            looksLikeSchemelessCredentialOrHost(trimmed) ->
                throw UsageException("Job URL must include an explicit scheme (e.g. 'https://...') or be a job path.")
            else -> parseRelativeOrLogicalPath(trimmed, profileBaseUrl)
        }
    }

    /**
     * Derives a valid `CONFIG-03` short job alias suggestion from [jobPath]'s leaf name.
     */
    fun suggestAlias(jobPath: JenkinsJobPath): String {
        val leaf = jobPath.leafName.lowercase()
        val cleaned =
            NON_ALIAS_CHARS.replace(leaf, "-")
                .let { REPEATED_DASHES.replace(it, "-") }
                .trim('-', '.', '_')
        return cleaned.ifEmpty { "service" }
    }

    private fun parseFullJobUrl(
        rawUrl: String,
        profileBaseUrl: String,
    ): JenkinsJobPath {
        val safeUrl = redactUrlForDiagnostics(rawUrl)
        val uri =
            try {
                URI(rawUrl)
            } catch (e: URISyntaxException) {
                throw UsageException("Invalid Jenkins job URL '$safeUrl': ${e.reason}", e)
            }
        val urlOrigin = Origin.parse(rawUrl)
        val profileOrigin = Origin.parse(profileBaseUrl)
        requireUsage(urlOrigin == profileOrigin) {
            "Job URL origin '${urlOrigin.canonical()}' does not match active profile origin '${profileOrigin.canonical()}'. " +
                "Switch profiles or create one matching '${urlOrigin.canonical()}'."
        }

        val basePath = extractProfileBasePath(profileBaseUrl)
        val rawPath = (uri.rawPath ?: "").trimEnd('/')
        val relativePath =
            if (basePath.isNotEmpty()) {
                PathNormalizer.stripContextPathPrefix(rawPath, basePath)
                    ?: throw UsageException(
                        "Job URL path '$rawPath' does not match active profile prefix '$basePath'.",
                    )
            } else {
                rawPath
            }

        requireUsage(relativePath.startsWith("/job/")) {
            "URL '$safeUrl' does not point to a Jenkins job (expected '/job/<name>' segments)."
        }
        return extractJobSegments(relativePath, safeUrl)
    }

    private fun parseRelativeOrLogicalPath(
        rawPath: String,
        profileBaseUrl: String,
    ): JenkinsJobPath {
        val safeInput = redactUrlForDiagnostics(rawPath)
        val withoutQuery = rawPath.substringBefore('?').substringBefore('#').trimEnd('/')
        val basePath = extractProfileBasePath(profileBaseUrl)
        val stripped =
            if (withoutQuery.startsWith('/') && basePath.isNotEmpty()) {
                PathNormalizer.stripContextPathPrefix(withoutQuery, basePath) ?: withoutQuery
            } else {
                withoutQuery
            }
        val normalized = if (stripped.startsWith("job/")) "/$stripped" else stripped
        return if (normalized.startsWith("/job/")) {
            extractJobSegments(normalized, safeInput)
        } else {
            val cleaned = JenkinsJobPath.of(withoutQuery)
            requireUsage(cleaned.value.isNotEmpty()) { "Invalid Jenkins job path '$safeInput'" }
            cleaned
        }
    }

    private fun extractProfileBasePath(profileBaseUrl: String): String =
        URI(profileBaseUrl.trimEnd('/')).rawPath.orEmpty().trimEnd('/')

    private fun extractJobSegments(
        rawJobPath: String,
        safeInput: String,
    ): JenkinsJobPath {
        val parts = rawJobPath.trim('/').split('/')
        requireUsage(parts.size >= 2 && parts.size % 2 == 0) {
            "Expected a Jenkins job URL ending in '/job/<name>' (got '$safeInput'). " +
                "Paste the job URL rather than a build number or sub-page."
        }
        val names =
            buildList {
                var i = 0
                while (i < parts.size) {
                    requireUsage(parts[i] == "job" && parts[i + 1].isNotEmpty()) {
                        "Expected '/job/<name>' segments in '$safeInput' (found '/${parts[i]}/${parts[i + 1]}')."
                    }
                    val decoded =
                        PercentCodec.decodePreservingPlusOrNull(parts[i + 1])
                            ?: throw UsageException("Malformed percent-encoding in job segment '${parts[i + 1]}' of '$safeInput'")
                    requireUsage(isValidDecodedSegment(decoded)) {
                        "Invalid job segment '${parts[i + 1]}' in '$safeInput'"
                    }
                    add(decoded)
                    i += 2
                }
            }
        val joined = JenkinsJobPath.of(names.joinToString("/"))
        requireUsage(joined.value.isNotEmpty()) { "Invalid Jenkins job path in '$safeInput'" }
        return joined
    }

    private fun isValidDecodedSegment(decoded: String): Boolean =
        decoded.isNotBlank() &&
            decoded != "." &&
            decoded != ".." &&
            '/' !in decoded &&
            '\\' !in decoded &&
            decoded.none { it.code < 0x20 || it.code == 0x7F }

    private fun looksLikeSchemelessCredentialOrHost(input: String): Boolean {
        val beforeSlash = input.substringBefore('/').substringBefore('?').substringBefore('#')
        return '@' in beforeSlash && ':' in beforeSlash.substringBefore('@')
    }

    private fun redactUrlForDiagnostics(raw: String): String {
        val withoutQuery = raw.substringBefore('?').substringBefore('#')
        val schemeIdx = withoutQuery.indexOf("://")
        return if (schemeIdx >= 0) {
            val schemeEnd = schemeIdx + 3
            val pathIdx = withoutQuery.indexOf('/', startIndex = schemeEnd).takeIf { it >= 0 } ?: withoutQuery.length
            val authority = withoutQuery.substring(schemeEnd, pathIdx)
            val safeAuthority = if ('@' in authority) authority.substringAfterLast('@') else authority
            withoutQuery.substring(0, schemeEnd) + safeAuthority + withoutQuery.substring(pathIdx)
        } else {
            val beforeSlash = withoutQuery.substringBefore('/')
            if ('@' in beforeSlash) {
                "<redacted>" + withoutQuery.substring(beforeSlash.length)
            } else {
                withoutQuery
            }
        }
    }
}

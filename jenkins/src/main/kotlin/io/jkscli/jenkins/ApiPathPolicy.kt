package io.jkscli.jenkins

import io.jkscli.core.model.JenkinsPathEncoder
import io.jkscli.core.model.UsageException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Enforces R29 & S5 allowlist and configured-job scoping for `jks api <path>`.
 *
 * Allowed read endpoints:
 * - `.../api/json`
 * - `.../api/xml`
 * - `.../wfapi/...`
 * - `.../consoleText`
 * - `.../logText/...`
 * - `.../testReport` / `.../testReport/...`
 * - `.../artifact/...`
 * - `/queue/api/json`, `/queue/api/xml`, `/queue/item/<id>/api/json`, `/queue/item/<id>/api/xml`
 * - `/whoAmI/api/json`, `/whoAmI/api/xml`
 *
 * Explicitly rejects full URLs, `//` collapsing, backslashes, `..` traversal (raw or multi-encoded),
 * `/build*` trigger paths, mutating queue endpoints (e.g. `/queue/cancelItem`), and any
 * non-root path outside configured profile jobs (including `/view/.../job/...`) unless
 * `allowUnrestrictedApi = true`.
 */
object ApiPathPolicy {
    private val ALLOWED_EXACT_SUFFIXES =
        listOf(
            "/api/json",
            "/api/xml",
            "/consoleText",
            "/testReport",
            "/wfapi",
        )

    private val ALLOWED_SEGMENT_CONTAINS =
        listOf(
            "/wfapi/",
            "/logText/",
            "/testReport/",
            "/artifact/",
        )

    private val ALLOWED_ROOT_READ_REGEX =
        Regex("""^/(?:api/(?:json|xml)|whoAmI(?:/api/(?:json|xml))?|queue(?:/item/[0-9]+)?/api/(?:json|xml))$""")

    private val ALLOWED_QUEUE_READ_REGEX =
        Regex("""^/queue(?:/item/[0-9]+)?/api/(?:json|xml)$""")

    fun validateAndNormalize(
        rawPath: String,
        configuredJobPaths: Collection<String>,
        allowUnrestrictedApi: Boolean,
    ): String {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) {
            throw UsageException("API path cannot be empty")
        }
        if ("://" in trimmed || trimmed.startsWith("//") || "//" in trimmed) {
            throw UsageException("Refusing invalid or full URL '$rawPath': pass a clean relative Jenkins path such as '/whoAmI/api/json'")
        }
        if ('\\' in trimmed) {
            throw UsageException("Refusing backslash in API path '$rawPath'")
        }
        if ('?' in trimmed || '#' in trimmed) {
            throw UsageException("API path '$rawPath' must not contain '?' or '#'; pass query parameters via --query k=v")
        }
        if (trimmed.any { it.isWhitespace() || it.code < 0x20 }) {
            throw UsageException("API path '$rawPath' contains illegal whitespace or control characters")
        }

        val normalized = if (trimmed.startsWith("/")) trimmed else "/$trimmed"
        val segments = normalized.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) {
            throw UsageException("API path '$rawPath' is not an allowlisted read endpoint")
        }

        // Check raw and multi-pass decoded segments for traversal (`..`, `/`, `\`) and `/build*` triggers
        // (ignoring filenames/folders under `/artifact/...` such as `artifact/build/app.jar`).
        var insideArtifactPath = false
        for (segment in segments) {
            val decodedOnce = safeDecode(segment)
            val decodedTwice = safeDecode(decodedOnce)
            for (candidate in listOf(segment, decodedOnce, decodedTwice)) {
                if (candidate == "." || candidate == ".." || ".." in candidate || '\\' in candidate) {
                    throw UsageException("Refusing path traversal in API path '$rawPath'")
                }
            }
            if (!insideArtifactPath && decodedOnce.startsWith("build", ignoreCase = true) && isBuildTriggerSegment(decodedOnce)) {
                throw UsageException(
                    "Refusing trigger endpoint in API path '$rawPath': 'jks api' is strictly read-only (S5)",
                )
            }
            if (decodedOnce == "artifact") {
                insideArtifactPath = true
            }
        }

        // `/queue/...` is strictly limited to read-only queue inspection (blocks `/queue/cancelItem`, etc.)
        if (normalized == "/queue" || normalized.startsWith("/queue/")) {
            if (!ALLOWED_QUEUE_READ_REGEX.matches(normalized)) {
                throw UsageException(
                    "Refusing non-read queue endpoint '$normalized': only /queue/api/json|xml and /queue/item/<id>/api/json|xml are allowed",
                )
            }
            return normalized
        }

        if (!isAllowlistedReadEndpoint(normalized)) {
            throw UsageException(
                "API path '$normalized' is not in the read-only allowlist " +
                    "(allowed: .../api/json, .../api/xml, .../wfapi/..., .../consoleText, " +
                    ".../logText/..., .../testReport/..., .../artifact/..., /queue/.../api/json, /whoAmI/...)",
            )
        }

        if (!allowUnrestrictedApi && !ALLOWED_ROOT_READ_REGEX.matches(normalized)) {
            enforceConfiguredJobScope(normalized, configuredJobPaths)
        }

        return normalized
    }

    private fun isBuildTriggerSegment(segment: String): Boolean {
        val lower = segment.lowercase()
        return lower == "build" ||
            lower == "buildwithparameters" ||
            lower.startsWith("buildbytoken") ||
            lower == "dobuild"
    }

    private fun isAllowlistedReadEndpoint(path: String): Boolean {
        if (ALLOWED_ROOT_READ_REGEX.matches(path)) return true
        if (ALLOWED_EXACT_SUFFIXES.any { path.endsWith(it) }) return true
        if (ALLOWED_SEGMENT_CONTAINS.any { it in path }) return true
        return false
    }

    private fun enforceConfiguredJobScope(
        normalizedPath: String,
        configuredJobPaths: Collection<String>,
    ) {
        if (!normalizedPath.startsWith("/job/")) {
            throw UsageException(
                "API path '$normalizedPath' is outside configured jobs for this profile. " +
                    "Use a configured /job/... path or set 'allow_unrestricted_api: true' to allow unrestricted read API access.",
            )
        }

        val allowedPrefixes =
            configuredJobPaths.map { jobPath ->
                "/" + JenkinsPathEncoder.jobPath(jobPath)
            }

        val permitted =
            allowedPrefixes.any { prefix ->
                normalizedPath == prefix || normalizedPath.startsWith("$prefix/")
            }

        if (!permitted) {
            throw UsageException(
                "API path '$normalizedPath' is outside configured jobs for this profile. " +
                    "Add the job to your profile or set 'allow_unrestricted_api: true' to allow unrestricted read API access.",
            )
        }
    }

    private fun safeDecode(segment: String): String =
        try {
            URLDecoder.decode(segment, StandardCharsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            segment
        }
}

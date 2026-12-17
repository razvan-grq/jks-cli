package io.jkscli.jenkins

import io.jkscli.core.model.JenkinsPathEncoder
import io.jkscli.core.model.Spec
import io.jkscli.core.model.UsageException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Enforces `API-01`, `API-02`, and `AUTH-03` structural whole-path allowlist and configured-job scoping
 * for `jks api <path>` and same-origin redirects.
 *
 * Scoped mode (`allowUnrestrictedApi = false`):
 * - `/whoAmI`, `/whoAmI/api/json`, `/whoAmI/api/xml`
 * - `/queue/item/<digits>/api/json`, `/queue/item/<digits>/api/xml`
 * - Configured `/job/<configured>...` followed by a known read endpoint only.
 *
 * Unrestricted mode (`allowUnrestrictedApi = true`):
 * - Also allows `/api/json`, `/api/xml`, `/queue/api/json`, `/queue/api/xml`, any `/job/...` or
 *   `/view/<name>/job/...` matching the same strict read-only endpoint grammar.
 *
 * Explicitly rejects `;` matrix parameters (raw or percent-encoded), full URLs, `//`, `\`,
 * `.`/`..` traversal, `/build*`, `/doDelete`, `/disable`, `/stop`, `/polling`, and arbitrary paths.
 */
@Spec("API-01", "API-02", "AUTH-03")
object ApiPathPolicy {
    private val DIGITS_REGEX = Regex("""^[0-9]+$""")
    private val BUILD_PERMALINKS =
        setOf(
            "lastBuild",
            "lastStableBuild",
            "lastSuccessfulBuild",
            "lastFailedBuild",
            "lastCompletedBuild",
            "lastUnsuccessfulBuild",
        )

    private val SCOPED_ROOT_READ_REGEX =
        Regex("""^/(?:whoAmI(?:/api/(?:json|xml))?|queue/item/[0-9]+/api/(?:json|xml))$""")

    private val UNRESTRICTED_ROOT_READ_REGEX =
        Regex("""^/(?:api/(?:json|xml)|queue/api/(?:json|xml))$""")

    fun validateAndNormalize(
        rawPath: String,
        configuredJobPaths: Collection<String>,
        allowUnrestrictedApi: Boolean,
    ): String {
        val normalized = validateRawCharactersAndSegments(rawPath)

        if (SCOPED_ROOT_READ_REGEX.matches(normalized)) {
            return normalized
        }

        if (UNRESTRICTED_ROOT_READ_REGEX.matches(normalized)) {
            if (!allowUnrestrictedApi) {
                throw UsageException(
                    "API path '$normalized' is refused in scoped mode (API-02: root listings can expose unlisted jobs). " +
                        "Set 'allow_unrestricted_api: true' in the profile to enable root /api and /queue listings.",
                )
            }
            return normalized
        }

        val segments = normalized.split('/').filter { it.isNotEmpty() }
        val jobSegments = parseAndValidateJobReadPath(segments, rawPath, allowUnrestrictedApi)

        if (!allowUnrestrictedApi) {
            enforceConfiguredJobScope(jobSegments, configuredJobPaths, normalized)
        }

        return normalized
    }

    /**
     * Validates a redirect target that lands back on the bound Jenkins origin (`AUTH-03`).
     * Never allows redirecting to `/build*`, `/doDelete`, or any non-read endpoint.
     */
    fun isAllowedReadPathOnBoundOrigin(
        rawPath: String,
        configuredJobPaths: Collection<String>,
        allowUnrestrictedApi: Boolean,
    ): Boolean =
        try {
            validateAndNormalize(rawPath, configuredJobPaths, allowUnrestrictedApi)
            true
        } catch (_: UsageException) {
            false
        }

    private fun validateRawCharactersAndSegments(rawPath: String): String {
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

        for (segment in segments) {
            val decodedOnce = safeDecode(segment)
            val decodedTwice = safeDecode(decodedOnce)
            for (candidate in listOf(segment, decodedOnce, decodedTwice)) {
                if (candidate == "." || candidate == ".." || '/' in candidate || '\\' in candidate) {
                    throw UsageException("Refusing path traversal or encoded separator in API path '$rawPath'")
                }
                if (';' in candidate) {
                    throw UsageException(
                        "Refusing matrix path parameter ';' in API path '$rawPath' (API-01)",
                    )
                }
            }
        }
        return normalized
    }

    /**
     * Parses a strict structural job read path:
     *   `(/view/<viewName>)? /job/<seg> (/job/<seg>)* <readSuffix>`
     * where `<readSuffix>` is either:
     *   - `/api/json` or `/api/xml`
     *   - `/<buildRef>` followed by one of the exact allowlisted build read endpoints.
     *
     * Returns the extracted `/job/<seg>...` prefix segments for configured-job scoping.
     */
    private fun parseAndValidateJobReadPath(
        segments: List<String>,
        rawPath: String,
        allowUnrestrictedApi: Boolean,
    ): List<String> {
        var idx = 0

        if (segments.size >= 2 && segments[0] == "view") {
            if (!allowUnrestrictedApi) {
                throw UsageException(
                    "API path '/${segments.joinToString("/")}' via /view/ is outside configured jobs. " +
                        "Use a configured /job/... path or set 'allow_unrestricted_api: true'.",
                )
            }
            idx = 2
        }

        val jobPrefixStart = idx
        while (idx + 1 < segments.size && segments[idx] == "job") {
            idx += 2
        }

        if (idx == jobPrefixStart) {
            throw UsageException(
                "API path '$rawPath' is not in the read-only allowlist",
            )
        }

        val jobPrefixSegments = segments.subList(jobPrefixStart, idx)
        val suffix = segments.subList(idx, segments.size)

        if (!isValidJobOrBuildReadSuffix(suffix)) {
            throw UsageException(
                "API path '$rawPath' is not an allowlisted read endpoint (API-01)",
            )
        }

        return jobPrefixSegments
    }

    private fun isValidJobOrBuildReadSuffix(suffix: List<String>): Boolean {
        if (suffix.isEmpty()) return false

        // Job-level metadata: `/api/json` or `/api/xml`
        if (suffix == listOf("api", "json") || suffix == listOf("api", "xml")) {
            return true
        }

        // Otherwise, the next segment MUST be a concrete build reference (number or permalink).
        val buildRef = suffix[0]
        if (!isBuildRef(buildRef)) return false

        val rest = suffix.subList(1, suffix.size)
        return isValidBuildEndpoint(rest)
    }

    private fun isBuildRef(segment: String): Boolean =
        DIGITS_REGEX.matches(segment) || segment in BUILD_PERMALINKS

    private fun isValidBuildEndpoint(rest: List<String>): Boolean =
        when {
            rest == listOf("api", "json") || rest == listOf("api", "xml") -> true
            rest == listOf("consoleText") || rest == listOf("timestamps") -> true
            rest == listOf("wfapi") || rest == listOf("wfapi", "describe") || rest == listOf("wfapi", "artifacts") -> true
            rest.size == 5 &&
                rest[0] == "execution" &&
                rest[1] == "node" &&
                DIGITS_REGEX.matches(rest[2]) &&
                rest[3] == "wfapi" &&
                (rest[4] == "describe" || rest[4] == "log") -> true
            rest == listOf("logText", "progressiveText") || rest == listOf("logText", "progressiveHtml") -> true
            rest == listOf("testReport") ||
                rest == listOf("testReport", "api", "json") ||
                rest == listOf("testReport", "api", "xml") -> true
            rest.size >= 2 && rest[0] == "artifact" -> true
            else -> false
        }

    private fun enforceConfiguredJobScope(
        jobPrefixSegments: List<String>,
        configuredJobPaths: Collection<String>,
        normalizedPath: String,
    ) {
        val requestedJobPrefix = "/" + jobPrefixSegments.joinToString("/")
        val allowedPrefixes =
            configuredJobPaths.map { jobPath ->
                "/" + JenkinsPathEncoder.jobPath(jobPath)
            }

        val permitted =
            allowedPrefixes.any { prefix ->
                requestedJobPrefix == prefix || requestedJobPrefix.startsWith("$prefix/job/")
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
            URLDecoder.decode(segment.replace("+", "%2B"), StandardCharsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            segment
        }
}

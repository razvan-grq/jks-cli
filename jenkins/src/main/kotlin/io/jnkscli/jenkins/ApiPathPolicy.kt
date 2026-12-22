package io.jnkscli.jenkins

import io.jnkscli.core.model.JenkinsJobPath
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.UsageException
import io.jnkscli.core.model.requireUsage
import io.jnkscli.core.text.AsciiTables

/**
 * Configured-job prefix scope for `jnks api` and same-origin redirects (`API-02`, `AUTH-03`).
 */
@Spec("API-02", "AUTH-03")
internal class ApiJobScope private constructor(
    private val allowedPrefixes: List<String>,
) {
    operator fun contains(requestedJobPrefix: String): Boolean =
        allowedPrefixes.any { prefix ->
            requestedJobPrefix == prefix || requestedJobPrefix.startsWith("$prefix/job/")
        }

    companion object {
        fun fromJobPaths(configuredJobPaths: Collection<String>): ApiJobScope =
            ApiJobScope(configuredJobPaths.map { "/" + JenkinsJobPath.of(it).toApiUrlPath() })
    }
}

/**
 * Enforces `API-01`, `API-02`, and `AUTH-03` structural whole-path allowlist and configured-job scoping
 * for `jnks api <path>` and same-origin redirects.
 *
 * Scoped mode (`allowUnrestrictedApi = false`):
 * - `/whoAmI`, `/whoAmI/api/json`, `/whoAmI/api/xml`
 * - `/queue/item/<digits>/api/json`, `/queue/item/<digits>/api/xml`
 * - Configured `/job/<configured>...` followed by a known read endpoint only.
 *
 * Unrestricted mode (`allowUnrestrictedApi = true`):
 * - Also allows `/api/json`, `/api/xml`, `/queue/api/json`, `/queue/api/xml`, any `/job/...` or
 *   `/view/<name>/job/...` matching the same strict read-only endpoint grammar.
 */
@Spec("API-01", "API-02", "AUTH-03")
object ApiPathPolicy {
    private const val ARTIFACT_SEGMENT = "artifact"
    private val BUILD_PERMALINKS =
        setOf(
            "lastBuild",
            "lastStableBuild",
            "lastSuccessfulBuild",
            "lastFailedBuild",
            "lastCompletedBuild",
            "lastUnsuccessfulBuild",
        )

    fun validateAndNormalize(
        rawPath: String,
        configuredJobPaths: Collection<String>,
        allowUnrestrictedApi: Boolean,
    ): String {
        val (normalized, segments) = ApiPathSegmentValidator.validateAndSplit(rawPath)

        if (isScopedRootRead(segments)) {
            return normalized
        }
        if (isUnrestrictedRootRead(segments)) {
            requireUsage(allowUnrestrictedApi) {
                "API path '$normalized' is refused in scoped mode (API-02: root listings can expose unlisted jobs). " +
                    "Set 'allow_unrestricted_api: true' in the profile to enable root /api and /queue listings."
            }
            return normalized
        }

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

    /** True when an already validated path downloads a build artifact (`<buildRef>/artifact/...`, `AUTH-03`). */
    internal fun isArtifactPath(normalizedPath: String): Boolean =
        normalizedPath.trim('/').split('/').zipWithNext().any { (ref, next) -> next == ARTIFACT_SEGMENT && isBuildRef(ref) }

    private fun isScopedRootRead(segments: List<String>): Boolean =
        when (segments.size) {
            1 -> segments[0] == "whoAmI"
            3 -> segments[0] == "whoAmI" && isApiFormat(segments[1], segments[2])
            5 ->
                segments[0] == "queue" &&
                    segments[1] == "item" &&
                    AsciiTables.isAsciiDigits(segments[2]) &&
                    isApiFormat(segments[3], segments[4])
            else -> false
        }

    private fun isUnrestrictedRootRead(segments: List<String>): Boolean =
        when (segments.size) {
            2 -> isApiFormat(segments[0], segments[1])
            3 -> segments[0] == "queue" && isApiFormat(segments[1], segments[2])
            else -> false
        }

    private fun isApiFormat(
        first: String,
        second: String,
    ): Boolean = first == "api" && (second == "json" || second == "xml")

    /**
     * Parses a strict structural job read path:
     *   `(/view/<viewName>)? /job/<seg> (/job/<seg>)* <readSuffix>`
     */
    private fun parseAndValidateJobReadPath(
        segments: List<String>,
        rawPath: String,
        allowUnrestrictedApi: Boolean,
    ): List<String> {
        val jobPrefixStart = skipOptionalViewPrefix(segments, allowUnrestrictedApi)
        var idx = jobPrefixStart
        while (idx + 1 < segments.size && segments[idx] == "job") {
            idx += 2
        }
        requireUsage(idx > jobPrefixStart) {
            "API path '$rawPath' is not in the read-only allowlist"
        }

        val jobPrefixSegments = segments.subList(jobPrefixStart, idx)
        val suffix = segments.subList(idx, segments.size)
        requireUsage(isValidJobOrBuildReadSuffix(suffix)) {
            "API path '$rawPath' is not an allowlisted read endpoint (API-01)"
        }
        return jobPrefixSegments
    }

    private fun skipOptionalViewPrefix(
        segments: List<String>,
        allowUnrestrictedApi: Boolean,
    ): Int {
        if (segments.size < 2 || segments[0] != "view") return 0
        requireUsage(allowUnrestrictedApi) {
            "API path '/${segments.joinToString("/")}' via /view/ is outside configured jobs. " +
                "Use a configured /job/... path or set 'allow_unrestricted_api: true'."
        }
        return 2
    }

    private fun isValidJobOrBuildReadSuffix(suffix: List<String>): Boolean {
        if (suffix.isEmpty()) return false
        if (suffix.size == 2 && isApiFormat(suffix[0], suffix[1])) return true
        if (!isBuildRef(suffix[0])) return false
        return isValidBuildEndpoint(suffix.subList(1, suffix.size))
    }

    private fun isBuildRef(segment: String): Boolean =
        AsciiTables.isAsciiDigits(segment) || segment in BUILD_PERMALINKS

    private fun isValidBuildEndpoint(rest: List<String>): Boolean =
        when (rest.size) {
            1 -> rest[0] in SINGLE_SEGMENT_BUILD_ENDPOINTS
            2 -> isTwoSegmentBuildEndpoint(rest[0], rest[1])
            3 -> (rest[0] == "testReport" && isApiFormat(rest[1], rest[2])) || rest[0] == ARTIFACT_SEGMENT
            5 -> isValidNodeWfApiEndpoint(rest) || rest[0] == ARTIFACT_SEGMENT
            else -> rest.size >= 2 && rest[0] == ARTIFACT_SEGMENT
        }

    private fun isTwoSegmentBuildEndpoint(
        first: String,
        second: String,
    ): Boolean =
        isApiFormat(first, second) ||
            (first == "wfapi" && (second == "describe" || second == "artifacts")) ||
            (first == "logText" && (second == "progressiveText" || second == "progressiveHtml")) ||
            first == ARTIFACT_SEGMENT

    private val SINGLE_SEGMENT_BUILD_ENDPOINTS = setOf("consoleText", "timestamps", "wfapi", "testReport")

    private fun isValidNodeWfApiEndpoint(rest: List<String>): Boolean =
        rest[0] == "execution" &&
            rest[1] == "node" &&
            AsciiTables.isAsciiDigits(rest[2]) &&
            rest[3] == "wfapi" &&
            (rest[4] == "describe" || rest[4] == "log")

    private fun enforceConfiguredJobScope(
        jobPrefixSegments: List<String>,
        configuredJobPaths: Collection<String>,
        normalizedPath: String,
    ) {
        val requestedJobPrefix = "/" + jobPrefixSegments.joinToString("/")
        val scope = ApiJobScope.fromJobPaths(configuredJobPaths)
        requireUsage(requestedJobPrefix in scope) {
            "API path '$normalizedPath' is outside configured jobs for this profile. " +
                "Add the job to your profile or set 'allow_unrestricted_api: true' to allow unrestricted read API access."
        }
    }
}

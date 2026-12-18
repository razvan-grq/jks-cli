package io.jkscli.jenkins

import io.jkscli.core.model.JenkinsPathEncoder
import io.jkscli.core.model.Spec
import io.jkscli.core.model.UsageException
import io.jkscli.core.text.AsciiTables
import io.jkscli.core.text.PathNormalizer
import io.jkscli.core.text.PercentCodec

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
 * `.`/`..` traversal (raw, once- or twice-decoded), `%2F` encoded separators, `/build*`, `/doDelete`,
 * `/disable`, `/stop`, `/polling`, and arbitrary paths. A twice-encoded `%252F` inside a segment is
 * allowed because it is how Jenkins names multibranch children (`feature%252Fx`, `NAMING-02`).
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
        val (normalized, segments) = validateRawCharactersAndSegments(rawPath)

        if (isScopedRootRead(segments)) {
            return normalized
        }

        if (isUnrestrictedRootRead(segments)) {
            if (!allowUnrestrictedApi) {
                throw UsageException(
                    "API path '$normalized' is refused in scoped mode (API-02: root listings can expose unlisted jobs). " +
                        "Set 'allow_unrestricted_api: true' in the profile to enable root /api and /queue listings.",
                )
            }
            return normalized
        }

        val jobSegments = parseAndValidateJobReadPath(segments, rawPath, allowUnrestrictedApi)

        if (!allowUnrestrictedApi) {
            enforceConfiguredJobScope(jobSegments, configuredJobPaths, normalized)
        }

        return normalized
    }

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

    private fun validateRawCharactersAndSegments(rawPath: String): Pair<String, List<String>> {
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
        if (hasIllegalWhitespaceOrControl(trimmed)) {
            throw UsageException("API path '$rawPath' contains illegal whitespace or control characters")
        }

        val normalized = if (trimmed.startsWith("/")) trimmed else "/$trimmed"
        val segments = ArrayList<String>(8)
        PathNormalizer.forEachSegment(normalized) { start, end ->
            val segment = normalized.substring(start, end)
            validateSegment(segment, rawPath)
            segments.add(segment)
        }
        if (segments.isEmpty()) {
            throw UsageException("API path '$rawPath' is not an allowlisted read endpoint")
        }
        return normalized to segments
    }

    private fun hasIllegalWhitespaceOrControl(value: String): Boolean {
        for (i in 0 until value.length) {
            val ch = value[i]
            if (ch.code < 0x20 || ch.isWhitespace()) return true
        }
        return false
    }

    /**
     * API-01: checks one `/`-delimited segment raw, decoded once, and decoded twice.
     *
     * - No form may be `.`/`..` (`%2e%2e`, `%252E%252E`), contain `\`, or contain `;` (matrix parameter).
     * - Neither the raw nor the once-decoded form may contain `/` (`%2F`, `..%2F..%2Fbuild`).
     * - A `/` that only appears after the second decode (`%252F`) is how Jenkins names multibranch
     *   children (`feature%252Fx`, `NAMING-02`) and is allowed, provided no `/`-separated component of
     *   the twice-decoded form is empty, `.`, or `..` (`x%252F..%252Fbuild` is refused).
     */
    private fun validateSegment(
        segment: String,
        rawPath: String,
    ) {
        val decodedOnce = PercentCodec.decodePreservingPlus(segment)
        val decodedTwice = PercentCodec.decodePreservingPlus(decodedOnce)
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

    private fun hasDotOrBackslash(value: String): Boolean = isDotSegment(value) || '\\' in value

    private fun hasUnsafeSlashComponent(value: String): Boolean {
        var start = 0
        val len = value.length
        while (true) {
            val slash = value.indexOf('/', start)
            val end = if (slash == -1) len else slash
            val segLen = end - start
            if (segLen == 0) return true
            if (segLen == 1 && value[start] == '.') return true
            if (segLen == 2 && value[start] == '.' && value[start + 1] == '.') return true
            if (slash == -1) return false
            start = slash + 1
        }
    }

    private fun isDotSegment(value: String): Boolean = value == "." || value == ".."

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
        if (suffix.size == 2 && isApiFormat(suffix[0], suffix[1])) {
            return true
        }

        // Otherwise, the next segment MUST be a concrete build reference (number or permalink).
        val buildRef = suffix[0]
        if (!isBuildRef(buildRef)) return false

        val rest = suffix.subList(1, suffix.size)
        return isValidBuildEndpoint(rest)
    }

    private fun isBuildRef(segment: String): Boolean =
        AsciiTables.isAsciiDigits(segment) || segment in BUILD_PERMALINKS

    private fun isValidBuildEndpoint(rest: List<String>): Boolean =
        when (rest.size) {
            1 -> rest[0] == "consoleText" || rest[0] == "timestamps" || rest[0] == "wfapi" || rest[0] == "testReport"
            2 ->
                isApiFormat(rest[0], rest[1]) ||
                    (rest[0] == "wfapi" && (rest[1] == "describe" || rest[1] == "artifacts")) ||
                    (rest[0] == "logText" && (rest[1] == "progressiveText" || rest[1] == "progressiveHtml")) ||
                    rest[0] == ARTIFACT_SEGMENT
            3 -> (rest[0] == "testReport" && isApiFormat(rest[1], rest[2])) || rest[0] == ARTIFACT_SEGMENT
            5 ->
                (
                    rest[0] == "execution" &&
                        rest[1] == "node" &&
                        AsciiTables.isAsciiDigits(rest[2]) &&
                        rest[3] == "wfapi" &&
                        (rest[4] == "describe" || rest[4] == "log")
                ) || rest[0] == ARTIFACT_SEGMENT
            else -> rest.size >= 2 && rest[0] == ARTIFACT_SEGMENT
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
}

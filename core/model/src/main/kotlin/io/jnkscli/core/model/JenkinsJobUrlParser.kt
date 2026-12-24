package io.jnkscli.core.model

import io.jnkscli.core.text.PathNormalizer
import java.net.URI

/**
 * Reads the job that `jnks init` asks for: a [JenkinsLink], a `/job/...` path or a plain `Folder/Job` path
 * (`CONFIG-07`, `NAMING-02`). A link must belong to the profile's Jenkins; this is checked before any request.
 */
@Spec("CONFIG-07", "NAMING-02", "NAMING-04")
object JenkinsJobUrlParser {
    private val NON_ALIAS_CHARS = Regex("[^a-zA-Z0-9._-]+")
    private val REPEATED_DASHES = Regex("-+")

    /**
     * Reads [rawInput] as a job on the Jenkins at [profileBaseUrl].
     */
    fun parseForProfile(
        rawInput: String,
        profileBaseUrl: String,
    ): JenkinsJobPath {
        val trimmed = rawInput.trim()
        requireUsage(trimmed.isNotEmpty()) { "Jenkins job URL or path cannot be empty" }
        return when {
            "://" in trimmed -> parseJobLink(trimmed, profileBaseUrl)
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

    private fun parseJobLink(
        rawUrl: String,
        profileBaseUrl: String,
    ): JenkinsJobPath {
        val link =
            requireNotNullUsage(JenkinsLink.parseOrNull(rawUrl, profileBaseUrl)) {
                "This link does not point to a job on '$profileBaseUrl'. Paste the address of the job page there, " +
                    "or use a profile for '${JenkinsLink.originOf(rawUrl).canonical()}'."
            }
        requireUsage(link.build == null) { "This link points to one build. Paste the address of its job instead." }
        return link.jobPath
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
                    add(JenkinsLink.decodeJobName(parts[i + 1]))
                    i += 2
                }
            }
        val joined = JenkinsJobPath.of(names.joinToString("/"))
        requireUsage(joined.value.isNotEmpty()) { "Invalid Jenkins job path in '$safeInput'" }
        return joined
    }

    private fun looksLikeSchemelessCredentialOrHost(input: String): Boolean {
        val beforeSlash = input.substringBefore('/').substringBefore('?').substringBefore('#')
        return '@' in beforeSlash && ':' in beforeSlash.substringBefore('@')
    }

    private fun redactUrlForDiagnostics(raw: String): String {
        val withoutQuery = raw.substringBefore('?').substringBefore('#')
        val beforeSlash = withoutQuery.substringBefore('/')
        return if ('@' in beforeSlash) "<redacted>" + withoutQuery.substring(beforeSlash.length) else withoutQuery
    }
}

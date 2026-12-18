package io.jkscli.core.config

import io.jkscli.core.model.Origin
import io.jkscli.core.text.PathNormalizer
import io.jkscli.core.model.Spec
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.nio.file.Path

@Serializable
data class ProtectedParamRuleYaml(
    @SerialName("safe_values")
    val safeValues: List<String> = emptyList(),
)

@Serializable
data class GlobalConfigYaml(
    @SerialName("default_profile")
    val defaultProfile: String? = null,
    @SerialName("protected_branches")
    val protectedBranches: List<String> = emptyList(),
    @SerialName("protected_params")
    val protectedParams: Map<String, ProtectedParamRuleYaml> = emptyMap(),
    val aliases: Map<String, Map<String, String>> = emptyMap(),
)

@Serializable
data class JobConfigYaml(
    val path: String,
    @SerialName("repo_match")
    val repoMatch: String? = null,
    val triggerable: Boolean = true,
    @SerialName("protected_branches")
    val protectedBranches: List<String> = emptyList(),
    @SerialName("protected_params")
    val protectedParams: Map<String, ProtectedParamRuleYaml> = emptyMap(),
    @SerialName("param_aliases")
    val paramAliases: Map<String, String> = emptyMap(),
    val aliases: Map<String, Map<String, String>> = emptyMap(),
)

@Serializable
data class ProfileConfigYaml(
    val url: String,
    val user: String,
    @SerialName("tls_trust")
    val tlsTrust: String? = null,
    @SerialName("allow_unlisted_jobs")
    val allowUnlistedJobs: Boolean = false,
    @SerialName("allow_unrestricted_api")
    val allowUnrestrictedApi: Boolean = false,
    @SerialName("allow_insecure_localhost")
    val allowInsecureLocalhost: Boolean = false,
    @SerialName("require_tty_for_protected")
    val requireTtyForProtected: Boolean = true,
    @SerialName("request_timeout_seconds")
    val requestTimeoutSeconds: Int? = null,
    @SerialName("idle_timeout_seconds")
    val idleTimeoutSeconds: Int? = null,
    @SerialName("protected_branches")
    val protectedBranches: List<String> = emptyList(),
    @SerialName("protected_params")
    val protectedParams: Map<String, ProtectedParamRuleYaml> = emptyMap(),
    val aliases: Map<String, Map<String, String>> = emptyMap(),
    val jobs: Map<String, JobConfigYaml> = emptyMap(),
)

/**
 * Strict closed-schema DTO for `profiles/<name>.aliases.yaml` (`CONFIG-03`).
 * Only `aliases` and `jobs:<existing-job-alias>:{ param_aliases, aliases }` are allowed.
 */
@Spec("CONFIG-03")
@Serializable
data class AliasesOverlayYaml(
    val aliases: Map<String, Map<String, String>> = emptyMap(),
    val jobs: Map<String, JobAliasesOverlayYaml> = emptyMap(),
)

@Serializable
data class JobAliasesOverlayYaml(
    @SerialName("param_aliases")
    val paramAliases: Map<String, String> = emptyMap(),
    val aliases: Map<String, Map<String, String>> = emptyMap(),
)

enum class AliasSource(
    val wireName: String,
) {
    GLOBAL("config.yaml"),
    PROFILE("profile"),
    PROFILE_OVERLAY("aliases.yaml"),
    JOB("job"),
    JOB_OVERLAY("job.aliases.yaml"),
}

data class ResolvedJobConfig(
    val alias: String,
    val path: String,
    val repoMatch: String? = null,
    val triggerable: Boolean = true,
    val protectedBranches: Set<String> = emptySet(),
    val protectedParams: Map<String, Set<String>> = emptyMap(),
    val paramAliases: Map<String, String> = emptyMap(),
    val aliases: Map<String, Map<String, String>> = emptyMap(),
    val paramAliasSources: Map<String, AliasSource> = emptyMap(),
    val aliasSources: Map<String, AliasSource> = emptyMap(),
)

data class ResolvedProfileConfig(
    val name: String,
    val url: String,
    val origin: Origin,
    val user: String,
    val tlsTrust: String? = null,
    val allowUnlistedJobs: Boolean = false,
    val allowUnrestrictedApi: Boolean = false,
    val allowInsecureLocalhost: Boolean = false,
    val requireTtyForProtected: Boolean = true,
    val requestTimeoutSeconds: Int? = null,
    val idleTimeoutSeconds: Int? = null,
    val protectedBranches: Set<String> = emptySet(),
    val protectedParams: Map<String, Set<String>> = emptyMap(),
    val aliases: Map<String, Map<String, String>> = emptyMap(),
    val jobs: Map<String, ResolvedJobConfig> = emptyMap(),
    val aliasSources: Map<String, AliasSource> = emptyMap(),
) {
    fun findJobByAliasOrPath(jobRef: String): ResolvedJobConfig? {
        jobs[jobRef]?.let { return it }
        val normalized = normalizeJobPath(jobRef)
        return jobs[normalized]
            ?: jobs.values.firstOrNull { normalizeJobPath(it.path).equals(normalized, ignoreCase = true) }
    }

    /**
     * If [fullPath] targets a direct child `<configured-job>/<child>` of a configured job
     * (case-insensitively, matching Jenkins item resolution), returns `(configuredJob, rawChild)`.
     */
    fun findParentJobForChildPath(fullPath: String): Pair<ResolvedJobConfig, String>? {
        val normalized = normalizeJobPath(fullPath)
        val slashIdx = normalized.lastIndexOf('/')
        if (slashIdx <= 0 || slashIdx == normalized.lastIndex) return null
        val parentPath = normalized.substring(0, slashIdx)
        val childSegment = normalized.substring(slashIdx + 1)
        val parentJob =
            jobs.values.firstOrNull { normalizeJobPath(it.path).equals(parentPath, ignoreCase = true) }
                ?: return null
        return parentJob to childSegment
    }

    fun aliasForJobPath(jobPath: String): String {
        val normalized = normalizeJobPath(jobPath)
        return jobs.values.firstOrNull { normalizeJobPath(it.path).equals(normalized, ignoreCase = true) }?.alias
            ?: jobPath
    }

    companion object {
        internal fun normalizeJobPath(raw: String): String =
            PathNormalizer.normalizeSlashes(raw, trimSegments = true)
    }
}

data class ResolvedConfig(
    val configDir: Path,
    val defaultProfile: String? = null,
    val profiles: Map<String, ResolvedProfileConfig> = emptyMap(),
)

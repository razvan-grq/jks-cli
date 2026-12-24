package io.jnkscli.core.config

import io.jnkscli.core.model.ConfiguredJobLookup
import io.jnkscli.core.model.ConfiguredJobRef
import io.jnkscli.core.model.CredentialBackend
import io.jnkscli.core.model.JenkinsJobPath
import io.jnkscli.core.model.JenkinsPathEncoder
import io.jnkscli.core.model.Origin
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.Target
import io.jnkscli.core.model.requireUsage
import io.jnkscli.core.text.PercentCodec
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
    @SerialName("credential_store")
    val credentialStore: String? = null,
    @SerialName("token_cmd")
    val tokenCmd: List<String> = emptyList(),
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
) {
    val safetyPolicy: SafetyPolicy
        get() = SafetyPolicy(protectedBranches = protectedBranches, protectedParams = protectedParams)
}

data class MatchedChildJob(
    val parentJob: ResolvedJobConfig,
    val childSegment: String,
)

data class ResolvedProfileConfig(
    val name: String,
    val url: String,
    val origin: Origin,
    val user: String,
    val tlsTrust: String? = null,
    val credentialBackend: CredentialBackend = CredentialBackend.File,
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
) : ConfiguredJobLookup {
    val safetyPolicy: SafetyPolicy
        get() = SafetyPolicy(protectedBranches = protectedBranches, protectedParams = protectedParams)

    override fun configuredJobRefs(): List<ConfiguredJobRef> =
        jobs.values.map { ConfiguredJobRef(alias = it.alias, path = it.path) }

    fun findJobByAliasOrPath(jobRef: String): ResolvedJobConfig? {
        jobs[jobRef]?.let { return it }
        val normalized = JenkinsJobPath.of(jobRef)
        return jobs[normalized.value]
            ?: jobs.values.firstOrNull { normalized matches it.path }
    }

    /**
     * If [fullPath] targets a direct child `<configured-job>/<child>` of a configured job
     * (case-insensitively, matching Jenkins item resolution), returns [MatchedChildJob].
     */
    fun findParentJobForChildPath(fullPath: String): MatchedChildJob? {
        val candidate = JenkinsJobPath.of(fullPath)
        val parentPath = candidate.parent ?: return null
        val parentJob = jobs.values.firstOrNull { parentPath matches it.path } ?: return null
        return MatchedChildJob(parentJob = parentJob, childSegment = candidate.leafName)
    }

    /**
     * Names the job at [path] the way `run list` prints it (`NAMING-04`): the alias, `<alias>:<branch>` below a
     * configured job, or the path itself.
     */
    fun targetFor(path: JenkinsJobPath): Target {
        jobs.values.firstOrNull { path matches it.path }?.let { return Target(job = it.alias, child = null) }
        val branch = PercentCodec.decodePreservingPlus(path.leafName)
        val asPath = unlistedTarget(path, branch = null)
        // Only a name that turns back into the same Jenkins job may be shortened.
        if (JenkinsPathEncoder.encodeBranchJobName(branch) != path.leafName) return asPath
        findParentJobForChildPath(path.value)?.let { return Target(job = it.parentJob.alias, child = branch) }
        val parent = path.parent ?: return asPath
        // A plain job name can contain neither; an '@' in the job part of a run ID would read as a profile.
        val mustBeBranch = '%' in path.leafName || '@' in path.leafName
        return if (mustBeBranch) unlistedTarget(parent, branch) else asPath
    }

    // Aliases win over paths, so a top-level job named like another job's alias has no name of its own.
    private fun unlistedTarget(
        path: JenkinsJobPath,
        branch: String?,
    ): Target {
        val namesake = jobs[path.value]
        requireUsage(namesake == null) {
            "The Jenkins job '${path.value}' has the same name as your alias for '${namesake?.path}'. Rename the alias to use this job."
        }
        return Target(job = path.value, child = branch)
    }

    override fun aliasForJobPath(jobPath: String): String {
        val normalized = JenkinsJobPath.of(jobPath)
        return jobs.values.firstOrNull { normalized matches it.path }?.alias
            ?: jobPath
    }

    override fun fullPathForJobRef(jobRef: String): String =
        findJobByAliasOrPath(jobRef)?.path ?: jobRef
}

data class ResolvedConfig(
    val configDir: Path,
    val defaultProfile: String? = null,
    val profiles: Map<String, ResolvedProfileConfig> = emptyMap(),
)

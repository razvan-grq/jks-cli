package io.jnkscli.core.config

import io.jnkscli.core.model.GitContext
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.Target
import io.jnkscli.core.model.UsageException
import io.jnkscli.core.text.matchesGlob
import io.jnkscli.core.text.nullIfBlank

data class ResolvedJobTarget(
    val jenkinsPath: String,
    val configuredJob: ResolvedJobConfig?,
) {
    val displayName: String
        get() = configuredJob?.alias ?: jenkinsPath
}

/**
 * Context inference engine (`CONFIG-04`):
 * - Profile: `-P/--profile` (or `<profile>@`) -> `JNKS_PROFILE` -> `repo_match` glob -> `default_profile`.
 * - Job: explicit job alias or Jenkins path -> `repo_match` glob in active profile.
 * - Branch: explicit branch -> local git branch (or `@{u}` when `--upstream` is set).
 */
@Spec("CONFIG-04")
object ContextResolver {
    const val PROFILE_ENV: String = "JNKS_PROFILE"

    fun rejectConflictingTargetAndFlags(
        positionalTarget: String?,
        jobFlag: String?,
        branchFlag: String?,
    ) {
        if (positionalTarget != null && (jobFlag != null || branchFlag != null)) {
            throw UsageException(
                "Cannot combine positional target '$positionalTarget' with -j/--job or -b/--branch",
            )
        }
    }

    fun resolveProfile(
        config: ResolvedConfig,
        explicitProfile: String? = null,
        envProfile: String? = System.getenv(PROFILE_ENV),
        gitContext: GitContext? = null,
    ): ResolvedProfileConfig {
        if (explicitProfile != null) {
            return requireProfile(config, explicitProfile, source = "flag/prefix")
        }

        val fromEnv = envProfile.nullIfBlank()
        if (fromEnv != null) {
            return requireProfile(config, fromEnv, source = PROFILE_ENV)
        }

        if (gitContext != null && gitContext.ambiguousRemotes.isNotEmpty()) {
            throw UsageException(
                "Multiple git remotes found (${gitContext.ambiguousRemotes.joinToString(", ")}) and no 'origin'. " +
                    "Select a profile explicitly with -P/--profile.",
            )
        }

        gitContext?.normalizedRemoteUrl?.let { remoteUrl ->
            findProfileByRepoMatch(config, remoteUrl)?.let { return it }
        }

        val defaultName = config.defaultProfile
        if (defaultName != null) {
            return requireProfile(config, defaultName, source = "default_profile in config.yaml")
        }

        if (config.profiles.isEmpty()) {
            throw UsageException(
                "No profiles configured in '${config.configDir}'. Run 'jnks auth login' to set up a profile.",
            )
        }

        val available = config.profiles.keys.sorted().joinToString(", ")
        throw UsageException(
            "Could not infer profile (no -P/--profile, $PROFILE_ENV, matching repo_match, or default_profile). " +
                "Available profiles: $available",
        )
    }

    private fun findProfileByRepoMatch(
        config: ResolvedConfig,
        remoteUrl: String,
    ): ResolvedProfileConfig? {
        val matchingProfiles =
            config.profiles.values.filter { profile ->
                profile.jobs.values.any { job ->
                    job.repoMatch != null && (remoteUrl matchesGlob job.repoMatch)
                }
            }
        return when (matchingProfiles.size) {
            0 -> null
            1 -> matchingProfiles.single()
            else -> {
                val names = matchingProfiles.joinToString(", ", transform = ResolvedProfileConfig::name)
                throw UsageException(
                    "Ambiguous git repo_match for '$remoteUrl': matched multiple profiles ($names). " +
                        "Select one explicitly with -P/--profile.",
                )
            }
        }
    }

    fun resolveJob(
        profile: ResolvedProfileConfig,
        explicitJob: String? = null,
        gitContext: GitContext? = null,
    ): ResolvedJobTarget? {
        if (explicitJob != null) {
            val configured = profile.findJobByAliasOrPath(explicitJob)
            return if (configured != null) {
                ResolvedJobTarget(jenkinsPath = configured.path, configuredJob = configured)
            } else {
                ResolvedJobTarget(jenkinsPath = explicitJob.trim('/'), configuredJob = null)
            }
        }

        if (gitContext != null && gitContext.ambiguousRemotes.isNotEmpty()) {
            throw UsageException(
                "Multiple git remotes found (${gitContext.ambiguousRemotes.joinToString(", ")}) and no 'origin'. " +
                    "Select a job explicitly with -j/--job.",
            )
        }

        val remoteUrl = gitContext?.normalizedRemoteUrl ?: return null
        val matchingJobs =
            profile.jobs.values.filter { job ->
                job.repoMatch != null && (remoteUrl matchesGlob job.repoMatch)
            }

        return when (matchingJobs.size) {
            0 -> null
            1 -> {
                val job = matchingJobs.single()
                ResolvedJobTarget(jenkinsPath = job.path, configuredJob = job)
            }

            else -> {
                val names = matchingJobs.joinToString(", ", transform = ResolvedJobConfig::alias)
                throw UsageException(
                    "Ambiguous git repo_match for '$remoteUrl' in profile '${profile.name}': " +
                        "matched multiple jobs ($names). Select one explicitly with -j/--job.",
                )
            }
        }
    }

    fun resolveBranch(
        explicitBranch: String? = null,
        useUpstream: Boolean = false,
        gitContext: GitContext? = null,
    ): String {
        if (explicitBranch != null) {
            if (explicitBranch.isBlank()) {
                throw UsageException("Branch name cannot be blank")
            }
            return explicitBranch
        }

        if (gitContext == null) {
            throw UsageException("Could not infer git branch (not inside a git repository). Pass -b/--branch explicitly.")
        }

        if (useUpstream) {
            return gitContext.upstreamBranch
                ?: throw UsageException("Current git branch has no upstream (@{u}). Pass -b/--branch explicitly.")
        }

        if (gitContext.detachedHead) {
            throw UsageException("Git HEAD is detached; cannot infer branch. Pass -b/--branch explicitly.")
        }

        return gitContext.localBranch
            ?: throw UsageException("Could not determine local git branch. Pass -b/--branch explicitly.")
    }

    fun parseTargetOrFlags(
        positionalTarget: String?,
        jobFlag: String?,
        branchFlag: String?,
    ): Target? {
        rejectConflictingTargetAndFlags(positionalTarget, jobFlag, branchFlag)
        return when {
            positionalTarget != null -> Target.parse(positionalTarget)
            jobFlag != null || branchFlag != null -> Target(job = jobFlag, child = branchFlag)
            else -> null
        }
    }

    private fun requireProfile(
        config: ResolvedConfig,
        name: String,
        source: String,
    ): ResolvedProfileConfig =
        config.profiles[name]
            ?: throw UsageException(
                "Profile '$name' (from $source) not found in '${config.configDir.resolve("profiles")}'. " +
                    "Available: ${config.profiles.keys.sorted().joinToString(", ").ifEmpty { "(none)" }}",
            )
}

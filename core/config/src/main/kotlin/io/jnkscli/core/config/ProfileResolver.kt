package io.jnkscli.core.config

import io.jnkscli.core.model.CredentialBackend
import io.jnkscli.core.model.IdentifierRules
import io.jnkscli.core.model.Origin
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.UsageException
import io.jnkscli.core.model.requireUsage
import io.jnkscli.core.text.nullIfBlank
import io.jnkscli.core.text.trimmedOrNull
import java.nio.file.Path
import kotlin.io.path.isRegularFile

private data class LayeredAliases<V>(
    val values: Map<String, V> = emptyMap(),
    val sources: Map<String, AliasSource> = emptyMap(),
) {
    infix fun overriddenBy(layer: Pair<Map<String, V>, AliasSource>): LayeredAliases<V> {
        val (entries, source) = layer
        if (entries.isEmpty()) return this
        return LayeredAliases(
            values = values + entries,
            sources = sources + entries.keys.associateWith { source },
        )
    }
}

/**
 * Validates and merges a single profile YAML plus optional `.aliases.yaml` overlay into a
 * [ResolvedProfileConfig] (`CONFIG-02`, `CONFIG-03`).
 */
@Spec("CONFIG-02", "CONFIG-03")
internal object ProfileResolver {
    fun loadSingle(
        configDir: Path,
        profileName: String,
    ): ResolvedProfileConfig {
        IdentifierRules.validateProfileName(profileName)
        val context = ProfileDirectoryScanner.createContext(configDir, skipBrokenProfiles = false)
        val profilePath = ConfigPaths.profileFile(context.profilesDir, profileName)
        requireUsage(profilePath.isRegularFile()) {
            val available = ConfigPaths.listProfileNames(context.configDir).joinToString(", ").ifEmpty { "(none)" }
            "Profile '$profileName' not found in '${context.profilesDir}'. Available profiles: $available"
        }
        return loadProfileFromDisk(profileName, context)
    }

    fun loadAll(
        configDir: Path,
        skipBrokenProfiles: Boolean,
    ): ConfigLoadResult = ProfileDirectoryScanner.loadAll(configDir, skipBrokenProfiles)

    fun loadProfileFromDisk(
        profileName: String,
        context: ProfileLoadContext,
    ): ResolvedProfileConfig {
        val profilePath = ConfigPaths.profileFile(context.profilesDir, profileName)
        val profileYaml = ConfigFilesStore.loadProfileYaml(profilePath)
        val overlayPath = ConfigPaths.overlayFile(context.profilesDir, profileName)
        val overlayYaml =
            if (overlayPath.isRegularFile()) {
                ConfigFilesStore.loadAliasesOverlay(overlayPath)
            } else {
                null
            }
        return resolveProfile(profileName, profileYaml, overlayYaml, overlayPath, context)
    }

    private fun resolveProfile(
        profileName: String,
        profileYaml: ProfileConfigYaml,
        overlayYaml: AliasesOverlayYaml?,
        overlayPath: Path,
        context: ProfileLoadContext,
    ): ResolvedProfileConfig {
        val normalizedUrl = Origin.normalizeBaseUrl(profileYaml.url)
        val origin = Origin.parse(normalizedUrl)
        validateProfileInputs(profileName, profileYaml, overlayYaml, overlayPath)
        val credentialBackend = resolveCredentialBackend(profileName, profileYaml)

        val profileSafety =
            context.globalSafety tightenedWith
                SafetyPolicy.fromYaml(profileYaml.protectedBranches, profileYaml.protectedParams)
        val profileAliases =
            LayeredAliases<Map<String, String>>()
                .overriddenBy(context.globalYaml.aliases to AliasSource.GLOBAL)
                .overriddenBy(profileYaml.aliases to AliasSource.PROFILE)
                .overriddenBy(overlayYaml?.aliases.orEmpty() to AliasSource.PROFILE_OVERLAY)
        val resolvedJobs =
            profileYaml.jobs.mapValues { (jobAlias, jobYaml) ->
                resolveJobConfig(jobAlias, jobYaml, overlayYaml?.jobs?.get(jobAlias), profileSafety)
            }

        return ResolvedProfileConfig(
            name = profileName,
            url = normalizedUrl,
            origin = origin,
            user = profileYaml.user.trim(),
            tlsTrust = ConfigPaths.resolveTlsTrustPath(profileYaml.tlsTrust, context.configDir),
            credentialBackend = credentialBackend,
            allowUnlistedJobs = profileYaml.allowUnlistedJobs,
            allowUnrestrictedApi = profileYaml.allowUnrestrictedApi,
            allowInsecureLocalhost = profileYaml.allowInsecureLocalhost,
            requireTtyForProtected = profileYaml.requireTtyForProtected,
            requestTimeoutSeconds = profileYaml.requestTimeoutSeconds,
            idleTimeoutSeconds = profileYaml.idleTimeoutSeconds,
            protectedBranches = profileSafety.protectedBranches,
            protectedParams = profileSafety.protectedParams,
            aliases = profileAliases.values,
            jobs = resolvedJobs,
            aliasSources = profileAliases.sources,
        )
    }

    private fun validateProfileInputs(
        profileName: String,
        profileYaml: ProfileConfigYaml,
        overlayYaml: AliasesOverlayYaml?,
        overlayPath: Path,
    ) {
        validateProfileFields(profileName, profileYaml)
        validateJobDefinitions(profileName, profileYaml.jobs)
        validateOverlayJobAliases(profileName, profileYaml.jobs.keys, overlayYaml, overlayPath)
    }

    private fun validateProfileFields(
        profileName: String,
        profileYaml: ProfileConfigYaml,
    ) {
        requireUsage(profileYaml.user.isNotBlank()) { "Profile '$profileName' has a blank 'user' field" }
        requireUsage(profileYaml.requestTimeoutSeconds == null || profileYaml.requestTimeoutSeconds > 0) {
            "Profile '$profileName' request_timeout_seconds must be positive"
        }
        requireUsage(profileYaml.idleTimeoutSeconds == null || profileYaml.idleTimeoutSeconds > 0) {
            "Profile '$profileName' idle_timeout_seconds must be positive"
        }
    }

    // AUTH-08: resolve profile credential backend (file, keychain, or argv-only token_cmd).
    private fun resolveCredentialBackend(
        profileName: String,
        profileYaml: ProfileConfigYaml,
    ): CredentialBackend {
        val rawStore = profileYaml.credentialStore.trimmedOrNull()?.lowercase()
        val hasTokenCmd = profileYaml.tokenCmd.isNotEmpty()
        requireUsage(!(rawStore != null && hasTokenCmd)) {
            "Profile '$profileName' cannot set both 'credential_store' and 'token_cmd'"
        }
        if (hasTokenCmd) {
            return CredentialBackend.TokenCommand(profileYaml.tokenCmd)
        }
        return when (rawStore) {
            null, "file" -> CredentialBackend.File
            "keychain" -> CredentialBackend.Keychain
            else ->
                throw UsageException(
                    "Profile '$profileName' has unsupported credential_store '$rawStore' (expected 'file' or 'keychain')",
                )
        }
    }

    private fun validateJobDefinitions(
        profileName: String,
        jobs: Map<String, JobConfigYaml>,
    ) {
        for ((jobAlias, jobYaml) in jobs) {
            IdentifierRules.validateJobAlias(jobAlias)
            requireUsage(jobYaml.path.isNotBlank()) { "Job '$jobAlias' in profile '$profileName' has a blank 'path'" }
        }
    }

    private fun validateOverlayJobAliases(
        profileName: String,
        knownJobAliases: Set<String>,
        overlayYaml: AliasesOverlayYaml?,
        overlayPath: Path,
    ) {
        for (overlayJobAlias in overlayYaml?.jobs?.keys.orEmpty()) {
            requireUsage(overlayJobAlias in knownJobAliases) {
                "Unknown job alias '$overlayJobAlias' in '$overlayPath': " +
                    "must already be defined in 'profiles/$profileName.yaml'"
            }
        }
    }

    private fun resolveJobConfig(
        jobAlias: String,
        jobYaml: JobConfigYaml,
        jobOverlay: JobAliasesOverlayYaml?,
        profileSafety: SafetyPolicy,
    ): ResolvedJobConfig {
        val jobSafety =
            profileSafety tightenedWith SafetyPolicy.fromYaml(jobYaml.protectedBranches, jobYaml.protectedParams)
        val paramAliases =
            LayeredAliases<String>()
                .overriddenBy(jobYaml.paramAliases to AliasSource.JOB)
                .overriddenBy(jobOverlay?.paramAliases.orEmpty() to AliasSource.JOB_OVERLAY)
        val jobAliases =
            LayeredAliases<Map<String, String>>()
                .overriddenBy(jobYaml.aliases to AliasSource.JOB)
                .overriddenBy(jobOverlay?.aliases.orEmpty() to AliasSource.JOB_OVERLAY)
        return ResolvedJobConfig(
            alias = jobAlias,
            path = jobYaml.path.trim('/'),
            repoMatch = jobYaml.repoMatch.nullIfBlank(),
            triggerable = jobYaml.triggerable,
            protectedBranches = jobSafety.protectedBranches,
            protectedParams = jobSafety.protectedParams,
            paramAliases = paramAliases.values,
            aliases = jobAliases.values,
            paramAliasSources = paramAliases.sources,
            aliasSources = jobAliases.sources,
        )
    }
}

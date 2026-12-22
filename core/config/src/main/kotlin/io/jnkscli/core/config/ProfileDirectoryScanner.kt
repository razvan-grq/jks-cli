package io.jnkscli.core.config

import io.jnkscli.core.model.IdentifierRules
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.UsageException
import java.nio.file.Path
import kotlin.io.path.isDirectory

internal data class ProfileLoadContext(
    val configDir: Path,
    val profilesDir: Path,
    val globalYaml: GlobalConfigYaml,
    val globalSafety: SafetyPolicy,
    val skipBrokenProfiles: Boolean = false,
)

private sealed interface ProfileLoadOutcome {
    data class Loaded(
        val name: String,
        val config: ResolvedProfileConfig,
    ) : ProfileLoadOutcome

    data class Skipped(
        val validProfileName: String?,
        val warning: String,
    ) : ProfileLoadOutcome
}

/**
 * Scans `profiles/` for profile and `.aliases.yaml` files, skipping malformed unrelated profiles
 * with warnings when requested (`CONFIG-02`, `CONFIG-03`).
 */
@Spec("CONFIG-02", "CONFIG-03")
internal object ProfileDirectoryScanner {
    fun loadAll(
        configDir: Path,
        skipBrokenProfiles: Boolean,
    ): ConfigLoadResult {
        val context = createContext(configDir, skipBrokenProfiles)
        val (profiles, warnings) =
            if (context.profilesDir.isDirectory()) {
                loadProfilesDirectory(context)
            } else {
                emptyMap<String, ResolvedProfileConfig>() to emptyList()
            }

        context.globalYaml.defaultProfile?.let(IdentifierRules::validateProfileName)

        return ConfigLoadResult(
            config =
                ResolvedConfig(
                    configDir = context.configDir,
                    defaultProfile = context.globalYaml.defaultProfile,
                    profiles = profiles,
                ),
            warnings = warnings,
        )
    }

    fun createContext(
        configDir: Path,
        skipBrokenProfiles: Boolean,
    ): ProfileLoadContext {
        val normalizedDir = configDir.toAbsolutePath().normalize()
        val globalYaml = ConfigFilesStore.loadGlobalConfig(ConfigPaths.configFile(normalizedDir))
        val globalSafety = SafetyPolicy.fromYaml(globalYaml.protectedBranches, globalYaml.protectedParams)
        return ProfileLoadContext(
            configDir = normalizedDir,
            profilesDir = ConfigPaths.profilesDir(normalizedDir),
            globalYaml = globalYaml,
            globalSafety = globalSafety,
            skipBrokenProfiles = skipBrokenProfiles,
        )
    }

    private fun loadProfilesDirectory(
        context: ProfileLoadContext,
    ): Pair<Map<String, ResolvedProfileConfig>, List<String>> {
        val yamlFiles = ConfigPaths.listYamlFilesInDir(context.profilesDir)
        val (aliasFiles, profileFiles) = yamlFiles.partition { it.endsWith(ConfigPaths.ALIASES_SUFFIX) }

        val outcomes = profileFiles.map { fileName -> tryLoadProfileEntry(fileName, context) }
        val profiles =
            outcomes
                .asSequence()
                .filterIsInstance<ProfileLoadOutcome.Loaded>()
                .associate { it.name to it.config }
        val skipped = outcomes.filterIsInstance<ProfileLoadOutcome.Skipped>()
        val knownProfileNames = profiles.keys + skipped.mapNotNull(ProfileLoadOutcome.Skipped::validProfileName)
        val profileWarnings = skipped.map(ProfileLoadOutcome.Skipped::warning)
        val aliasWarnings = collectOrphanAliasWarnings(aliasFiles, knownProfileNames, context.skipBrokenProfiles)
        return profiles to (profileWarnings + aliasWarnings)
    }

    private fun tryLoadProfileEntry(
        fileName: String,
        context: ProfileLoadContext,
    ): ProfileLoadOutcome {
        val profileName = fileName.removeSuffix(ConfigPaths.YAML_SUFFIX)
        var validatedName: String? = null
        return try {
            validatedName = IdentifierRules.validateProfileName(profileName)
            val resolved = ProfileResolver.loadProfileFromDisk(profileName, context)
            ProfileLoadOutcome.Loaded(profileName, resolved)
        } catch (e: UsageException) {
            if (!context.skipBrokenProfiles) throw e
            ProfileLoadOutcome.Skipped(
                validProfileName = validatedName,
                warning = "Warning: skipping malformed profile 'profiles/$fileName': ${e.message}",
            )
        }
    }

    private fun collectOrphanAliasWarnings(
        aliasFiles: List<String>,
        validProfileNames: Set<String>,
        skipBrokenProfiles: Boolean,
    ): List<String> =
        aliasFiles.mapNotNull { aliasFile ->
            val targetName = aliasFile.removeSuffix(ConfigPaths.ALIASES_SUFFIX)
            if (targetName in validProfileNames) {
                null
            } else {
                val msg = "Found aliases file 'profiles/$aliasFile' without a matching 'profiles/$targetName.yaml'"
                if (!skipBrokenProfiles) throw UsageException(msg)
                "Warning: $msg"
            }
        }
}

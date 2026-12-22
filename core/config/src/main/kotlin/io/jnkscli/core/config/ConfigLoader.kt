package io.jnkscli.core.config

import io.jnkscli.core.model.CredentialBackend
import io.jnkscli.core.model.IdentifierRules
import io.jnkscli.core.model.Spec
import io.jnkscli.core.text.nullIfBlank
import java.nio.file.Path
import kotlin.io.path.isRegularFile

data class ConfigLoadResult(
    val config: ResolvedConfig,
    val warnings: List<String> = emptyList(),
)

/**
 * Public facade for loading, resolving, and mutating `jnks` configuration files
 * (`CONFIG-01`, `CONFIG-02`, `CONFIG-03`, `CONFIG-05`, `AUTH-04`).
 */
@Spec("CONFIG-01", "CONFIG-02", "CONFIG-03", "CONFIG-05", "AUTH-04")
object ConfigLoader {
    const val CONFIG_DIR_ENV: String = ConfigPaths.CONFIG_DIR_ENV

    fun defaultConfigDir(
        env: Map<String, String> = System.getenv(),
        userHome: String = System.getProperty("user.home"),
    ): Path = ConfigPaths.defaultConfigDir(env, userHome)

    /** What to do about settings left under the former name `jks`, or `null` when there are none (`CONFIG-01`). */
    fun formerConfigHint(configDir: Path): String? = ConfigPaths.formerConfigHint(configDir)

    /**
     * Loads a single named profile (plus `config.yaml` and optional `<name>.aliases.yaml`)
     * without touching unrelated profile files (`CONFIG-02`).
     */
    fun loadProfile(
        configDir: Path = defaultConfigDir(),
        profileName: String,
    ): ResolvedProfileConfig = ProfileResolver.loadSingle(configDir, profileName)

    fun listProfileNames(configDir: Path = defaultConfigDir()): List<String> =
        ConfigPaths.listProfileNames(configDir)

    fun load(configDir: Path = defaultConfigDir()): ResolvedConfig =
        ProfileResolver.loadAll(configDir, skipBrokenProfiles = false).config

    /**
     * Loads all valid profiles while skipping malformed unrelated profile files with warnings
     * so one broken profile never breaks inference for other profiles (`CONFIG-02`).
     */
    fun loadWithWarnings(configDir: Path = defaultConfigDir()): ConfigLoadResult =
        ProfileResolver.loadAll(configDir, skipBrokenProfiles = true)

    /**
     * Reads `default_profile` from `config.yaml` in isolation without loading profile files (`AUTH-05`, `CONFIG-05`).
     */
    fun readDefaultProfile(configDir: Path = defaultConfigDir()): String? {
        val raw =
            ConfigFilesStore.loadGlobalConfig(ConfigPaths.configFile(configDir))
                .defaultProfile
                .nullIfBlank()
                ?: return null
        return IdentifierRules.validateProfileName(raw)
    }

    fun setDefaultProfile(
        configDir: Path,
        profileName: String,
    ) {
        // Validate the target profile in isolation so an unrelated broken profile does not block switching.
        loadProfile(configDir, profileName)
        ConfigFilesStore.writeDefaultProfile(configDir, profileName)
    }

    fun saveProfile(
        configDir: Path,
        profileName: String,
        profile: ProfileConfigYaml,
    ) = ConfigFilesStore.saveProfile(configDir, profileName, profile)

    fun hasProfileFile(
        configDir: Path,
        profileName: String,
    ): Boolean {
        val valid = IdentifierRules.validateProfileName(profileName)
        return ConfigPaths.profileFile(ConfigPaths.profilesDir(configDir), valid).isRegularFile()
    }

    // AUTH-08: keep profiles/<name>.yaml aligned when `jnks auth login --store` changes an existing profile's backend.
    fun updateProfileCredentialStore(
        configDir: Path,
        profileName: String,
        backend: CredentialBackend.Storable,
    ) {
        val valid = IdentifierRules.validateProfileName(profileName)
        val profilePath = ConfigPaths.profileFile(ConfigPaths.profilesDir(configDir), valid)
        val current = ConfigFilesStore.loadProfileYaml(profilePath)
        val updated = current.copy(credentialStore = backend.wireName, tokenCmd = emptyList())
        ConfigFilesStore.saveProfile(configDir, valid, updated)
    }

    fun readProfileYaml(
        configDir: Path,
        profileName: String,
    ): ProfileConfigYaml {
        val valid = IdentifierRules.validateProfileName(profileName)
        return ConfigFilesStore.loadProfileYaml(ConfigPaths.profileFile(ConfigPaths.profilesDir(configDir), valid))
    }

    /**
     * Inserts or updates one job mapping in `profiles/<name>.yaml` while preserving comments,
     * sibling mappings, and safety overrides (`CONFIG-07`). New mappings explicitly set `triggerable: false`;
     * existing mappings keep their existing `triggerable` value unchanged.
     */
    @Spec("CONFIG-07", "CONFIG-01")
    fun upsertJobMapping(
        configDir: Path,
        profileName: String,
        alias: String,
        jobPath: String,
        repoMatch: String?,
    ): Path = ConfigFilesStore.upsertJobMapping(configDir, profileName, alias, jobPath, repoMatch)

    /**
     * Resolves `tls_trust` cleanly (`AUTH-04`):
     * - Expands leading `~/` against [userHome] (rejects `~otheruser`).
     * - Resolves relative paths against [configDir] (NEVER the current working directory).
     */
    fun resolveTlsTrustPath(
        rawPath: String?,
        configDir: Path,
        userHome: String = System.getProperty("user.home"),
    ): String? = ConfigPaths.resolveTlsTrustPath(rawPath, configDir, userHome)
}

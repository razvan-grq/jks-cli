package io.jkscli.core.config

import io.jkscli.core.io.AtomicFileWriter
import io.jkscli.core.io.FileIo
import io.jkscli.core.io.YamlCodec
import io.jkscli.core.model.IdentifierRules
import io.jkscli.core.model.Origin
import io.jkscli.core.model.UsageException
import java.nio.file.Files
import java.nio.file.Path

object ConfigLoader {
    const val CONFIG_DIR_ENV: String = "JKS_CONFIG_DIR"
    private const val ALIASES_SUFFIX = ".aliases.yaml"
    private const val YAML_SUFFIX = ".yaml"

    fun defaultConfigDir(
        env: Map<String, String> = System.getenv(),
        userHome: String = System.getProperty("user.home"),
    ): Path {
        val override = env[CONFIG_DIR_ENV]?.takeIf { it.isNotBlank() }
        return if (override != null) {
            Path.of(override).toAbsolutePath().normalize()
        } else {
            Path.of(userHome, ".config", "jks").toAbsolutePath().normalize()
        }
    }

    /**
     * Loads a single named profile (plus `config.yaml` and optional `<name>.aliases.yaml`)
     * without touching unrelated profile files (R23 isolation).
     */
    fun loadProfile(
        configDir: Path = defaultConfigDir(),
        profileName: String,
    ): ResolvedProfileConfig {
        IdentifierRules.validateProfileName(profileName)
        val normalizedDir = configDir.toAbsolutePath().normalize()
        val globalYaml = loadGlobalConfig(normalizedDir.resolve("config.yaml"))
        val globalProtectedParams =
            globalYaml.protectedParams.mapValues { (_, rule) -> rule.safeValues.toSet() }

        val profilesDir = normalizedDir.resolve("profiles")
        val profilePath = profilesDir.resolve("$profileName$YAML_SUFFIX")
        if (!Files.isRegularFile(profilePath)) {
            val available = listProfileNames(normalizedDir).joinToString(", ").ifEmpty { "(none)" }
            throw UsageException(
                "Profile '$profileName' not found in '$profilesDir'. Available profiles: $available",
            )
        }

        return loadSingleProfile(
            profileName = profileName,
            profilesDir = profilesDir,
            globalYaml = globalYaml,
            globalProtectedParams = globalProtectedParams,
        )
    }

    fun listProfileNames(configDir: Path = defaultConfigDir()): List<String> {
        val profilesDir = configDir.toAbsolutePath().normalize().resolve("profiles")
        if (!Files.isDirectory(profilesDir)) return emptyList()
        return Files.list(profilesDir).use { stream ->
            stream
                .filter { Files.isRegularFile(it) }
                .map { it.fileName.toString() }
                .filter { it.endsWith(YAML_SUFFIX) && !it.endsWith(ALIASES_SUFFIX) }
                .map { it.removeSuffix(YAML_SUFFIX) }
                .sorted()
                .toList()
        }
    }

    fun load(configDir: Path = defaultConfigDir()): ResolvedConfig {
        val normalizedDir = configDir.toAbsolutePath().normalize()
        val globalYaml = loadGlobalConfig(normalizedDir.resolve("config.yaml"))

        val globalProtectedParams =
            globalYaml.protectedParams.mapValues { (_, rule) -> rule.safeValues.toSet() }

        val profilesDir = normalizedDir.resolve("profiles")
        val profiles = LinkedHashMap<String, ResolvedProfileConfig>()

        if (Files.isDirectory(profilesDir)) {
            val yamlFiles = Files.list(profilesDir).use { stream ->
                    stream
                        .filter { Files.isRegularFile(it) }
                        .map { it.fileName.toString() }
                        .filter { it.endsWith(YAML_SUFFIX) }
                        .sorted()
                        .toList()
                }

            val profileFiles = yamlFiles.filterNot { it.endsWith(ALIASES_SUFFIX) }
            val aliasFiles = yamlFiles.filter { it.endsWith(ALIASES_SUFFIX) }

            val profileNames = LinkedHashSet<String>()
            for (fileName in profileFiles) {
                val profileName = fileName.removeSuffix(YAML_SUFFIX)
                IdentifierRules.validateProfileName(profileName)
                profileNames.add(profileName)

                profiles[profileName] =
                    loadSingleProfile(
                        profileName = profileName,
                        profilesDir = profilesDir,
                        globalYaml = globalYaml,
                        globalProtectedParams = globalProtectedParams,
                    )
            }

            // Detect orphan `<name>.aliases.yaml` files with no matching `<name>.yaml`
            for (aliasFile in aliasFiles) {
                val targetName = aliasFile.removeSuffix(ALIASES_SUFFIX)
                if (targetName !in profileNames) {
                    throw UsageException(
                        "Found aliases file 'profiles/$aliasFile' without a matching 'profiles/$targetName.yaml'",
                    )
                }
            }
        }

        if (globalYaml.defaultProfile != null) {
            IdentifierRules.validateProfileName(globalYaml.defaultProfile)
        }

        return ResolvedConfig(
            configDir = normalizedDir,
            defaultProfile = globalYaml.defaultProfile,
            profiles = profiles,
        )
    }

    fun setDefaultProfile(
        configDir: Path,
        profileName: String,
    ) {
        // Validate the target profile in isolation so an unrelated broken profile does not block switching.
        loadProfile(configDir, profileName)

        val configFile = configDir.resolve("config.yaml")
        val existing = loadGlobalConfig(configFile)
        val updated = existing.copy(defaultProfile = profileName)
        AtomicFileWriter.writeUtf8(
            configFile,
            YamlCodec.encode(GlobalConfigYaml.serializer(), updated),
        )
    }

    fun saveProfile(
        configDir: Path,
        profileName: String,
        profile: ProfileConfigYaml,
    ) {
        IdentifierRules.validateProfileName(profileName)
        Origin.normalizeBaseUrl(profile.url)
        if (profile.user.isBlank()) {
            throw UsageException("Profile '$profileName' user cannot be blank")
        }
        val profileFile = configDir.resolve("profiles").resolve("$profileName.yaml")
        AtomicFileWriter.writeUtf8(
            profileFile,
            YamlCodec.encode(ProfileConfigYaml.serializer(), profile),
        )
    }

    private fun loadSingleProfile(
        profileName: String,
        profilesDir: Path,
        globalYaml: GlobalConfigYaml,
        globalProtectedParams: Map<String, Set<String>>,
    ): ResolvedProfileConfig {
        val profilePath = profilesDir.resolve("$profileName$YAML_SUFFIX")
        val profileYaml =
            YamlCodec.decode(
                ProfileConfigYaml.serializer(),
                FileIo.readUtf8(profilePath),
                sourceName = profilePath.toString(),
                strict = true,
            )

        val overlayPath = profilesDir.resolve("$profileName$ALIASES_SUFFIX")
        val overlayYaml =
            if (Files.isRegularFile(overlayPath)) {
                loadAliasesOverlay(overlayPath)
            } else {
                null
            }

        return resolveProfile(
            profileName = profileName,
            globalYaml = globalYaml,
            globalProtectedParams = globalProtectedParams,
            profileYaml = profileYaml,
            overlayYaml = overlayYaml,
            overlayPath = overlayPath,
        )
    }

    private fun loadGlobalConfig(configFile: Path): GlobalConfigYaml {
        if (!Files.isRegularFile(configFile)) {
            return GlobalConfigYaml()
        }
        val text = FileIo.readUtf8(configFile)
        if (!hasYamlContent(text)) {
            return GlobalConfigYaml()
        }
        return YamlCodec.decode(
            GlobalConfigYaml.serializer(),
            text,
            sourceName = configFile.toString(),
            strict = true,
        )
    }

    private fun loadAliasesOverlay(overlayPath: Path): AliasesOverlayYaml {
        val text = FileIo.readUtf8(overlayPath)
        if (!hasYamlContent(text)) {
            return AliasesOverlayYaml()
        }
        return YamlCodec.decode(
            AliasesOverlayYaml.serializer(),
            text,
            sourceName = overlayPath.toString(),
            strict = true,
        )
    }

    private fun resolveProfile(
        profileName: String,
        globalYaml: GlobalConfigYaml,
        globalProtectedParams: Map<String, Set<String>>,
        profileYaml: ProfileConfigYaml,
        overlayYaml: AliasesOverlayYaml?,
        overlayPath: Path,
    ): ResolvedProfileConfig {
        val normalizedUrl = Origin.normalizeBaseUrl(profileYaml.url)
        val origin = Origin.parse(normalizedUrl)
        if (profileYaml.user.isBlank()) {
            throw UsageException("Profile '$profileName' has a blank 'user' field")
        }

        // Validate every job alias in profileYaml
        for ((jobAlias, jobYaml) in profileYaml.jobs) {
            IdentifierRules.validateJobAlias(jobAlias)
            if (jobYaml.path.isBlank()) {
                throw UsageException("Job '$jobAlias' in profile '$profileName' has a blank 'path'")
            }
        }

        // Closed-schema cross-check: every job key in `<name>.aliases.yaml` must exist in `<name>.yaml`
        if (overlayYaml != null) {
            for (overlayJobAlias in overlayYaml.jobs.keys) {
                if (overlayJobAlias !in profileYaml.jobs) {
                    throw UsageException(
                        "Unknown job alias '$overlayJobAlias' in '$overlayPath': " +
                            "must already be defined in 'profiles/$profileName.yaml'",
                    )
                }
            }
        }

        val profileProtectedBranches =
            SafetyMerger.mergeProtectedBranches(
                globalYaml.protectedBranches,
                profileYaml.protectedBranches,
            )

        val profileOwnProtectedParams =
            profileYaml.protectedParams.mapValues { (_, rule) -> rule.safeValues.toSet() }
        val profileProtectedParams =
            SafetyMerger.mergeProtectedParams(
                globalProtectedParams,
                profileOwnProtectedParams,
            )

        // Merge profile-level aliases: config.yaml < profiles/<name>.yaml < profiles/<name>.aliases.yaml
        val mergedProfileAliases = LinkedHashMap<String, Map<String, String>>()
        mergedProfileAliases.putAll(globalYaml.aliases)
        mergedProfileAliases.putAll(profileYaml.aliases)
        if (overlayYaml != null) {
            mergedProfileAliases.putAll(overlayYaml.aliases)
        }

        val resolvedJobs = LinkedHashMap<String, ResolvedJobConfig>()
        for ((jobAlias, jobYaml) in profileYaml.jobs) {
            val jobOverlay = overlayYaml?.jobs?.get(jobAlias)

            val jobProtectedBranches =
                SafetyMerger.mergeProtectedBranches(
                    profileProtectedBranches,
                    jobYaml.protectedBranches,
                )
            val jobOwnProtectedParams =
                jobYaml.protectedParams.mapValues { (_, rule) -> rule.safeValues.toSet() }
            val jobProtectedParams =
                SafetyMerger.mergeProtectedParams(
                    profileProtectedParams,
                    jobOwnProtectedParams,
                )

            val mergedParamAliases = LinkedHashMap<String, String>()
            mergedParamAliases.putAll(jobYaml.paramAliases)
            if (jobOverlay != null) {
                mergedParamAliases.putAll(jobOverlay.paramAliases)
            }

            val mergedJobAliases = LinkedHashMap<String, Map<String, String>>()
            mergedJobAliases.putAll(jobYaml.aliases)
            if (jobOverlay != null) {
                mergedJobAliases.putAll(jobOverlay.aliases)
            }

            resolvedJobs[jobAlias] =
                ResolvedJobConfig(
                    alias = jobAlias,
                    path = jobYaml.path.trim('/'),
                    repoMatch = jobYaml.repoMatch?.takeIf { it.isNotBlank() },
                    triggerable = jobYaml.triggerable,
                    protectedBranches = jobProtectedBranches,
                    protectedParams = jobProtectedParams,
                    paramAliases = mergedParamAliases,
                    aliases = mergedJobAliases,
                )
        }

        return ResolvedProfileConfig(
            name = profileName,
            url = normalizedUrl,
            origin = origin,
            user = profileYaml.user.trim(),
            tlsTrust = profileYaml.tlsTrust?.takeIf { it.isNotBlank() },
            allowUnlistedJobs = profileYaml.allowUnlistedJobs,
            allowUnrestrictedApi = profileYaml.allowUnrestrictedApi,
            allowInsecureLocalhost = profileYaml.allowInsecureLocalhost,
            requireTtyForProtected = profileYaml.requireTtyForProtected,
            protectedBranches = profileProtectedBranches,
            protectedParams = profileProtectedParams,
            aliases = mergedProfileAliases,
            jobs = resolvedJobs,
        )
    }

    private fun hasYamlContent(text: String): Boolean =
        text.lineSequence().any { line ->
            val trimmed = line.trim()
            trimmed.isNotEmpty() && !trimmed.startsWith("#")
        }
}

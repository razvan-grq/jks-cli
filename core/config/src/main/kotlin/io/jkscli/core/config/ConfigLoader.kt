package io.jkscli.core.config

import io.jkscli.core.io.AtomicFileWriter
import io.jkscli.core.io.FileIo
import io.jkscli.core.io.YamlCodec
import io.jkscli.core.model.IdentifierRules
import io.jkscli.core.model.Origin
import io.jkscli.core.model.Spec
import io.jkscli.core.model.UsageException
import java.nio.file.Files
import java.nio.file.Path

data class ConfigLoadResult(
    val config: ResolvedConfig,
    val warnings: List<String> = emptyList(),
)

@Spec("CONFIG-01", "CONFIG-02", "CONFIG-03", "CONFIG-05", "AUTH-04")
object ConfigLoader {
    const val CONFIG_DIR_ENV: String = "JKS_CONFIG_DIR"
    private const val ALIASES_SUFFIX = ".aliases.yaml"
    private const val YAML_SUFFIX = ".yaml"
    private val TOP_LEVEL_DEFAULT_PROFILE_REGEX = Regex("""^(default_profile\s*:\s*)([^#]*?)(#.*)?$""")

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
     * without touching unrelated profile files (`CONFIG-02`).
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
            configDir = normalizedDir,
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

    fun load(configDir: Path = defaultConfigDir()): ResolvedConfig =
        loadInternal(configDir, skipBrokenProfiles = false).config

    /**
     * Loads all valid profiles while skipping malformed unrelated profile files with warnings
     * so one broken profile never breaks inference for other profiles (`CONFIG-02`).
     */
    fun loadWithWarnings(configDir: Path = defaultConfigDir()): ConfigLoadResult =
        loadInternal(configDir, skipBrokenProfiles = true)

    fun setDefaultProfile(
        configDir: Path,
        profileName: String,
    ) {
        // Validate the target profile in isolation so an unrelated broken profile does not block switching.
        loadProfile(configDir, profileName)

        val configFile = configDir.toAbsolutePath().normalize().resolve("config.yaml")
        val updatedContent =
            if (Files.isRegularFile(configFile)) {
                updateDefaultProfilePreservingComments(FileIo.readUtf8(configFile), profileName)
            } else {
                YamlCodec.encode(GlobalConfigYaml.serializer(), GlobalConfigYaml(defaultProfile = profileName))
            }
        AtomicFileWriter.writeUtf8(configFile, updatedContent)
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

    /**
     * Resolves `tls_trust` cleanly (`AUTH-04`):
     * - Expands leading `~/` against [userHome] (rejects `~otheruser`).
     * - Resolves relative paths against [configDir] (NEVER the current working directory).
     */
    fun resolveTlsTrustPath(
        rawPath: String?,
        configDir: Path,
        userHome: String = System.getProperty("user.home"),
    ): String? {
        val trimmed = rawPath?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val expanded =
            when {
                trimmed == "~" -> throw UsageException("Invalid tls_trust '$rawPath': expected a PEM file path")
                trimmed.startsWith("~/") || trimmed.startsWith("~\\") ->
                    Path.of(userHome).resolve(trimmed.substring(2))
                trimmed.startsWith("~") ->
                    throw UsageException("Unsupported home syntax in tls_trust '$rawPath': use '~/' or an absolute path")
                else -> {
                    val candidate = Path.of(trimmed)
                    if (candidate.isAbsolute) candidate else configDir.resolve(candidate)
                }
            }
        return expanded.toAbsolutePath().normalize().toString()
    }

    private fun loadInternal(
        configDir: Path,
        skipBrokenProfiles: Boolean,
    ): ConfigLoadResult {
        val normalizedDir = configDir.toAbsolutePath().normalize()
        val globalYaml = loadGlobalConfig(normalizedDir.resolve("config.yaml"))
        val globalProtectedParams =
            globalYaml.protectedParams.mapValues { (_, rule) -> rule.safeValues.toSet() }

        val profilesDir = normalizedDir.resolve("profiles")
        val profiles = LinkedHashMap<String, ResolvedProfileConfig>()
        val warnings = mutableListOf<String>()

        if (Files.isDirectory(profilesDir)) {
            val yamlFiles =
                Files.list(profilesDir).use { stream ->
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
                try {
                    IdentifierRules.validateProfileName(profileName)
                    profileNames.add(profileName)
                    profiles[profileName] =
                        loadSingleProfile(
                            configDir = normalizedDir,
                            profileName = profileName,
                            profilesDir = profilesDir,
                            globalYaml = globalYaml,
                            globalProtectedParams = globalProtectedParams,
                        )
                } catch (e: UsageException) {
                    if (!skipBrokenProfiles) throw e
                    warnings.add("Warning: skipping malformed profile 'profiles/$fileName': ${e.message}")
                }
            }

            for (aliasFile in aliasFiles) {
                val targetName = aliasFile.removeSuffix(ALIASES_SUFFIX)
                if (targetName !in profileNames) {
                    val msg = "Found aliases file 'profiles/$aliasFile' without a matching 'profiles/$targetName.yaml'"
                    if (!skipBrokenProfiles) throw UsageException(msg)
                    warnings.add("Warning: $msg")
                }
            }
        }

        if (globalYaml.defaultProfile != null) {
            IdentifierRules.validateProfileName(globalYaml.defaultProfile)
        }

        return ConfigLoadResult(
            config =
                ResolvedConfig(
                    configDir = normalizedDir,
                    defaultProfile = globalYaml.defaultProfile,
                    profiles = profiles,
                ),
            warnings = warnings,
        )
    }

    private fun updateDefaultProfilePreservingComments(
        existingContent: String,
        profileName: String,
    ): String {
        val lineSep = if ("\r\n" in existingContent) "\r\n" else "\n"
        val rawLines = existingContent.split("\r\n", "\n").toMutableList()
        if (rawLines.isNotEmpty() && rawLines.last().isEmpty()) {
            rawLines.removeLast()
        }

        val quotedValue = "\"$profileName\""
        val replacedIndex = findTopLevelDefaultProfileLine(rawLines)
        if (replacedIndex != null) {
            val match = TOP_LEVEL_DEFAULT_PROFILE_REGEX.matchEntire(rawLines[replacedIndex])!!
            val commentPart = match.groupValues[3]
            val suffix = if (commentPart.isNotEmpty()) " $commentPart" else ""
            rawLines[replacedIndex] = "${match.groupValues[1]}$quotedValue$suffix"
        } else {
            val insertAt = findTopLevelInsertIndex(rawLines)
            rawLines.add(insertAt, "default_profile: $quotedValue")
        }
        return rawLines.joinToString(lineSep) + lineSep
    }

    private fun findTopLevelDefaultProfileLine(lines: List<String>): Int? {
        for (i in lines.indices) {
            val line = lines[i]
            if (line == "...") break
            if (TOP_LEVEL_DEFAULT_PROFILE_REGEX.matches(line)) return i
        }
        return null
    }

    private fun findTopLevelInsertIndex(lines: List<String>): Int {
        var idx = 0
        while (idx < lines.size) {
            val trimmed = lines[idx].trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("%")) {
                idx += 1
            } else if (trimmed == "---" || trimmed.startsWith("--- ")) {
                idx += 1
                break
            } else {
                break
            }
        }
        return idx
    }

    private fun loadSingleProfile(
        configDir: Path,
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
            configDir = configDir,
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
        configDir: Path,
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

        for ((jobAlias, jobYaml) in profileYaml.jobs) {
            IdentifierRules.validateJobAlias(jobAlias)
            if (jobYaml.path.isBlank()) {
                throw UsageException("Job '$jobAlias' in profile '$profileName' has a blank 'path'")
            }
        }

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
                SafetyMerger.mergeProtectedBranches(profileProtectedBranches, jobYaml.protectedBranches)
            val jobOwnProtectedParams =
                jobYaml.protectedParams.mapValues { (_, rule) -> rule.safeValues.toSet() }
            val jobProtectedParams =
                SafetyMerger.mergeProtectedParams(profileProtectedParams, jobOwnProtectedParams)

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

        if (profileYaml.requestTimeoutSeconds != null && profileYaml.requestTimeoutSeconds <= 0) {
            throw UsageException("Profile '$profileName' request_timeout_seconds must be positive")
        }
        if (profileYaml.idleTimeoutSeconds != null && profileYaml.idleTimeoutSeconds <= 0) {
            throw UsageException("Profile '$profileName' idle_timeout_seconds must be positive")
        }

        return ResolvedProfileConfig(
            name = profileName,
            url = normalizedUrl,
            origin = origin,
            user = profileYaml.user.trim(),
            tlsTrust = resolveTlsTrustPath(profileYaml.tlsTrust, configDir),
            allowUnlistedJobs = profileYaml.allowUnlistedJobs,
            allowUnrestrictedApi = profileYaml.allowUnrestrictedApi,
            allowInsecureLocalhost = profileYaml.allowInsecureLocalhost,
            requireTtyForProtected = profileYaml.requireTtyForProtected,
            requestTimeoutSeconds = profileYaml.requestTimeoutSeconds,
            idleTimeoutSeconds = profileYaml.idleTimeoutSeconds,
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

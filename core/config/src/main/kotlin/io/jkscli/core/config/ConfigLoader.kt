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
    private const val CONFIG_FILE_NAME = "config.yaml"
    private const val PROFILES_DIR_NAME = "profiles"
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
        val globalYaml = loadGlobalConfig(normalizedDir.resolve(CONFIG_FILE_NAME))
        val globalProtectedParams =
            globalYaml.protectedParams.mapValues { (_, rule) -> rule.safeValues.toSet() }

        val profilesDir = normalizedDir.resolve(PROFILES_DIR_NAME)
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
        val profilesDir = configDir.toAbsolutePath().normalize().resolve(PROFILES_DIR_NAME)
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

    /**
     * Reads `default_profile` from `config.yaml` in isolation without loading profile files (`AUTH-05`, `CONFIG-05`).
     */
    fun readDefaultProfile(configDir: Path = defaultConfigDir()): String? {
        val normalizedDir = configDir.toAbsolutePath().normalize()
        val raw = loadGlobalConfig(normalizedDir.resolve(CONFIG_FILE_NAME)).defaultProfile?.takeIf { it.isNotBlank() }
            ?: return null
        return IdentifierRules.validateProfileName(raw)
    }

    fun setDefaultProfile(
        configDir: Path,
        profileName: String,
    ) {
        // Validate the target profile in isolation so an unrelated broken profile does not block switching.
        loadProfile(configDir, profileName)

        val configFile = configDir.toAbsolutePath().normalize().resolve(CONFIG_FILE_NAME)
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
        val profileFile = configDir.resolve(PROFILES_DIR_NAME).resolve("$profileName.yaml")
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

    private fun loadInternal(
        configDir: Path,
        skipBrokenProfiles: Boolean,
    ): ConfigLoadResult {
        val normalizedDir = configDir.toAbsolutePath().normalize()
        val globalYaml = loadGlobalConfig(normalizedDir.resolve(CONFIG_FILE_NAME))
        val globalProtectedParams =
            globalYaml.protectedParams.mapValues { (_, rule) -> rule.safeValues.toSet() }

        val profilesDir = normalizedDir.resolve(PROFILES_DIR_NAME)
        val (profiles, warnings) =
            if (Files.isDirectory(profilesDir)) {
                loadProfilesDirectory(normalizedDir, profilesDir, globalYaml, globalProtectedParams, skipBrokenProfiles)
            } else {
                emptyMap<String, ResolvedProfileConfig>() to emptyList()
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

    private fun loadProfilesDirectory(
        normalizedDir: Path,
        profilesDir: Path,
        globalYaml: GlobalConfigYaml,
        globalProtectedParams: Map<String, Set<String>>,
        skipBrokenProfiles: Boolean,
    ): Pair<Map<String, ResolvedProfileConfig>, List<String>> {
        val yamlFiles = listYamlFilesInDir(profilesDir)
        val profileFiles = yamlFiles.filterNot { it.endsWith(ALIASES_SUFFIX) }
        val aliasFiles = yamlFiles.filter { it.endsWith(ALIASES_SUFFIX) }

        val outcomes =
            profileFiles.map { fileName ->
                tryLoadProfileEntry(fileName, normalizedDir, profilesDir, globalYaml, globalProtectedParams, skipBrokenProfiles)
            }
        val profiles =
            outcomes.filterIsInstance<ProfileLoadOutcome.Loaded>()
                .associate { it.name to it.config }
        val skipped = outcomes.filterIsInstance<ProfileLoadOutcome.Skipped>()
        val knownProfileNames = profiles.keys + skipped.mapNotNull { it.validProfileName }
        val profileWarnings = skipped.map { it.warning }
        val aliasWarnings = collectOrphanAliasWarnings(aliasFiles, knownProfileNames, skipBrokenProfiles)
        return profiles to (profileWarnings + aliasWarnings)
    }

    private fun listYamlFilesInDir(profilesDir: Path): List<String> =
        Files.list(profilesDir).use { stream ->
            stream
                .filter { Files.isRegularFile(it) }
                .map { it.fileName.toString() }
                .filter { it.endsWith(YAML_SUFFIX) }
                .sorted()
                .toList()
        }

    private fun tryLoadProfileEntry(
        fileName: String,
        normalizedDir: Path,
        profilesDir: Path,
        globalYaml: GlobalConfigYaml,
        globalProtectedParams: Map<String, Set<String>>,
        skipBrokenProfiles: Boolean,
    ): ProfileLoadOutcome {
        val profileName = fileName.removeSuffix(YAML_SUFFIX)
        var validatedName: String? = null
        return try {
            validatedName = IdentifierRules.validateProfileName(profileName)
            val resolved =
                loadSingleProfile(
                    configDir = normalizedDir,
                    profileName = profileName,
                    profilesDir = profilesDir,
                    globalYaml = globalYaml,
                    globalProtectedParams = globalProtectedParams,
                )
            ProfileLoadOutcome.Loaded(profileName, resolved)
        } catch (e: UsageException) {
            if (!skipBrokenProfiles) throw e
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
            val targetName = aliasFile.removeSuffix(ALIASES_SUFFIX)
            if (targetName in validProfileNames) {
                null
            } else {
                val msg = "Found aliases file 'profiles/$aliasFile' without a matching 'profiles/$targetName.yaml'"
                if (!skipBrokenProfiles) throw UsageException(msg)
                "Warning: $msg"
            }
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
            when {
                trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("%") -> idx += 1
                trimmed == "---" || trimmed.startsWith("--- ") -> return idx + 1
                else -> return idx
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
        if (!YamlCodec.hasContent(text)) {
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
        if (!YamlCodec.hasContent(text)) {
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
        validateProfileInputs(profileName, profileYaml, overlayYaml, overlayPath)

        val profileProtectedBranches =
            SafetyMerger.mergeProtectedBranches(globalYaml.protectedBranches, profileYaml.protectedBranches)
        val profileProtectedParams =
            SafetyMerger.mergeProtectedParams(
                globalProtectedParams,
                profileYaml.protectedParams.mapValues { (_, rule) -> rule.safeValues.toSet() },
            )
        val (mergedProfileAliases, profileAliasSources) =
            mergeWithSources(
                globalYaml.aliases to AliasSource.GLOBAL,
                profileYaml.aliases to AliasSource.PROFILE,
                overlayYaml?.aliases.orEmpty() to AliasSource.PROFILE_OVERLAY,
            )
        val resolvedJobs =
            profileYaml.jobs.mapValues { (jobAlias, jobYaml) ->
                resolveJobConfig(
                    jobAlias = jobAlias,
                    jobYaml = jobYaml,
                    jobOverlay = overlayYaml?.jobs?.get(jobAlias),
                    profileProtectedBranches = profileProtectedBranches,
                    profileProtectedParams = profileProtectedParams,
                )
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
            aliasSources = profileAliasSources,
        )
    }

    private fun validateProfileInputs(
        profileName: String,
        profileYaml: ProfileConfigYaml,
        overlayYaml: AliasesOverlayYaml?,
        overlayPath: Path,
    ) {
        if (profileYaml.user.isBlank()) {
            throw UsageException("Profile '$profileName' has a blank 'user' field")
        }
        if (profileYaml.requestTimeoutSeconds != null && profileYaml.requestTimeoutSeconds <= 0) {
            throw UsageException("Profile '$profileName' request_timeout_seconds must be positive")
        }
        if (profileYaml.idleTimeoutSeconds != null && profileYaml.idleTimeoutSeconds <= 0) {
            throw UsageException("Profile '$profileName' idle_timeout_seconds must be positive")
        }
        for ((jobAlias, jobYaml) in profileYaml.jobs) {
            IdentifierRules.validateJobAlias(jobAlias)
            if (jobYaml.path.isBlank()) {
                throw UsageException("Job '$jobAlias' in profile '$profileName' has a blank 'path'")
            }
        }
        for (overlayJobAlias in overlayYaml?.jobs?.keys.orEmpty()) {
            if (overlayJobAlias !in profileYaml.jobs) {
                throw UsageException(
                    "Unknown job alias '$overlayJobAlias' in '$overlayPath': " +
                        "must already be defined in 'profiles/$profileName.yaml'",
                )
            }
        }
    }

    private fun resolveJobConfig(
        jobAlias: String,
        jobYaml: JobConfigYaml,
        jobOverlay: JobAliasesOverlayYaml?,
        profileProtectedBranches: Set<String>,
        profileProtectedParams: Map<String, Set<String>>,
    ): ResolvedJobConfig {
        val jobProtectedBranches =
            SafetyMerger.mergeProtectedBranches(profileProtectedBranches, jobYaml.protectedBranches)
        val jobProtectedParams =
            SafetyMerger.mergeProtectedParams(
                profileProtectedParams,
                jobYaml.protectedParams.mapValues { (_, rule) -> rule.safeValues.toSet() },
            )
        val (mergedParamAliases, paramAliasSources) =
            mergeWithSources(
                jobYaml.paramAliases to AliasSource.JOB,
                jobOverlay?.paramAliases.orEmpty() to AliasSource.JOB_OVERLAY,
            )
        val (mergedJobAliases, jobAliasSources) =
            mergeWithSources(
                jobYaml.aliases to AliasSource.JOB,
                jobOverlay?.aliases.orEmpty() to AliasSource.JOB_OVERLAY,
            )
        return ResolvedJobConfig(
            alias = jobAlias,
            path = jobYaml.path.trim('/'),
            repoMatch = jobYaml.repoMatch?.takeIf { it.isNotBlank() },
            triggerable = jobYaml.triggerable,
            protectedBranches = jobProtectedBranches,
            protectedParams = jobProtectedParams,
            paramAliases = mergedParamAliases,
            aliases = mergedJobAliases,
            paramAliasSources = paramAliasSources,
            aliasSources = jobAliasSources,
        )
    }

    private fun <V> mergeWithSources(
        vararg layers: Pair<Map<String, V>, AliasSource>,
    ): Pair<Map<String, V>, Map<String, AliasSource>> {
        val values =
            buildMap {
                for ((entries, _) in layers) {
                    putAll(entries)
                }
            }
        val sources =
            buildMap {
                for ((entries, source) in layers) {
                    for (key in entries.keys) {
                        put(key, source)
                    }
                }
            }
        return values to sources
    }
}

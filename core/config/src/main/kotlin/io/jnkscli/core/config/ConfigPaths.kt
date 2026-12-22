package io.jnkscli.core.config

import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.UsageException
import io.jnkscli.core.text.nullIfBlank
import io.jnkscli.core.text.trimmedOrNull
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.useDirectoryEntries

/**
 * Config directory layout, profile file discovery, and `tls_trust` path resolution (`CONFIG-01`, `AUTH-04`).
 */
@Spec("CONFIG-01", "AUTH-04")
internal object ConfigPaths {
    const val CONFIG_DIR_ENV: String = "JNKS_CONFIG_DIR"
    private const val CONFIG_DIR_NAME: String = "jnks"
    private const val FORMER_CONFIG_DIR_NAME: String = "jks"
    const val CONFIG_FILE_NAME: String = "config.yaml"
    const val PROFILES_DIR_NAME: String = "profiles"
    const val ALIASES_SUFFIX: String = ".aliases.yaml"
    const val YAML_SUFFIX: String = ".yaml"

    fun defaultConfigDir(
        env: Map<String, String> = System.getenv(),
        userHome: String = System.getProperty("user.home"),
    ): Path {
        val override = env[CONFIG_DIR_ENV].nullIfBlank()
        return if (override != null) {
            Path.of(override).toAbsolutePath().normalize()
        } else {
            Path.of(userHome, ".config", CONFIG_DIR_NAME).toAbsolutePath().normalize()
        }
    }

    /**
     * What to do about settings saved before 0.7.0, when the command was `jks`, or `null` when there are none
     * (`CONFIG-01`). They are never read or moved automatically, because they hold credentials.
     */
    fun formerConfigHint(configDir: Path): String? {
        val former = configDir.resolveSibling(FORMER_CONFIG_DIR_NAME)
        val applies = configDir.name == CONFIG_DIR_NAME && !configDir.exists() && former.isDirectory()
        return if (applies) "jks is now called jnks; to keep your settings, rename '$former' to '$configDir'." else null
    }

    fun configFile(configDir: Path): Path = configDir.toAbsolutePath().normalize().resolve(CONFIG_FILE_NAME)

    fun profilesDir(configDir: Path): Path = configDir.toAbsolutePath().normalize().resolve(PROFILES_DIR_NAME)

    fun profileFile(
        profilesDir: Path,
        profileName: String,
    ): Path = profilesDir.resolve("$profileName$YAML_SUFFIX")

    fun overlayFile(
        profilesDir: Path,
        profileName: String,
    ): Path = profilesDir.resolve("$profileName$ALIASES_SUFFIX")

    fun listProfileNames(configDir: Path): List<String> {
        val dir = profilesDir(configDir)
        if (!dir.isDirectory()) return emptyList()
        return listYamlFilesInDir(dir)
            .filterNot { it.endsWith(ALIASES_SUFFIX) }
            .map { it.removeSuffix(YAML_SUFFIX) }
    }

    fun listYamlFilesInDir(profilesDir: Path): List<String> =
        profilesDir.useDirectoryEntries { entries ->
            entries
                .filter { it.isRegularFile() }
                .map(Path::name)
                .filter { it.endsWith(YAML_SUFFIX) }
                .sorted()
                .toList()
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
        val trimmed = rawPath.trimmedOrNull() ?: return null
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
}

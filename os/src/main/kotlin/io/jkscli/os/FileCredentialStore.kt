package io.jkscli.os

import io.jkscli.core.io.AtomicFileWriter
import io.jkscli.core.io.FileIo
import io.jkscli.core.io.PosixFileSecurity
import io.jkscli.core.io.YamlCodec
import io.jkscli.core.model.AuthException
import io.jkscli.core.model.Credential
import io.jkscli.core.model.CredentialStore
import io.jkscli.core.model.IdentifierRules
import io.jkscli.core.model.Origin
import io.jkscli.core.model.ProcessRunner
import io.jkscli.core.model.RuntimeJksException
import io.jkscli.core.model.Spec
import io.jkscli.core.model.UsageException
import kotlinx.serialization.Serializable
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap

@Serializable
internal data class CredentialEntryYaml(
    val origin: String,
    val token: String,
)

@Serializable
internal data class CredentialsFileYaml(
    val profiles: Map<String, CredentialEntryYaml> = emptyMap(),
)

/**
 * v1 file-backed [CredentialStore] (`~/.config/jks/credentials.yaml`, overridable via `JKS_CREDENTIALS`).
 *
 * Enforces `AUTH-01` and `AUTH-07` invariants:
 * - POSIX `0600` permissions & symlink refusal on load/update.
 * - Fast parent-walk `.git` guard below `$HOME` (zero `git` subprocess overhead on normal calls).
 * - Optional `verifySafeForLogin` check for `jks auth login`.
 * - Exact `origin` binding: mismatched origin exits `11` without ever leaking tokens.
 */
@Spec("AUTH-01", "AUTH-07")
class FileCredentialStore(
    val credentialsPath: Path,
    private val homeDir: Path = Path.of(System.getProperty("user.home")).toAbsolutePath().normalize(),
) : CredentialStore {
    override fun load(
        profileName: String,
        expectedOrigin: Origin,
    ): Credential? {
        IdentifierRules.validateProfileName(profileName)
        verifyOutsideGitRepo()

        if (!Files.exists(credentialsPath) && !Files.isSymbolicLink(credentialsPath)) {
            return null
        }

        PosixFileSecurity.requireOwnerOnlyPermissions(credentialsPath)
        val fileYaml = readCredentialsFile()
        val entry = fileYaml.profiles[profileName] ?: return null

        val storedOrigin =
            try {
                Origin.parse(entry.origin)
            } catch (e: UsageException) {
                throw AuthException(
                    "Stored credential for profile '$profileName' has invalid origin '${entry.origin}'",
                    e,
                )
            }

        if (storedOrigin != expectedOrigin) {
            throw AuthException(
                "Credential origin mismatch for profile '$profileName': " +
                    "stored token is bound to '${storedOrigin.canonical()}', " +
                    "but profile URL origin is '${expectedOrigin.canonical()}'. " +
                    "Refusing to send token (run 'jks auth login -P $profileName' to re-bind).",
            )
        }

        return Credential(origin = storedOrigin, token = entry.token)
    }

    override fun save(
        profileName: String,
        credential: Credential,
    ) {
        IdentifierRules.validateProfileName(profileName)
        verifyOutsideGitRepo()

        withWriteLock {
            val existing =
                if (Files.exists(credentialsPath) || Files.isSymbolicLink(credentialsPath)) {
                    PosixFileSecurity.requireOwnerOnlyPermissions(credentialsPath)
                    readCredentialsFile()
                } else {
                    CredentialsFileYaml()
                }

            val updatedProfiles = LinkedHashMap(existing.profiles)
            updatedProfiles[profileName] =
                CredentialEntryYaml(
                    origin = credential.origin.canonical(),
                    token = credential.token,
                )

            val encoded = YamlCodec.encode(CredentialsFileYaml.serializer(), CredentialsFileYaml(updatedProfiles))
            AtomicFileWriter.writeUtf8(credentialsPath, encoded, ownerOnly = true)
        }
    }

    override fun delete(profileName: String): Boolean {
        IdentifierRules.validateProfileName(profileName)
        verifyOutsideGitRepo()

        return withWriteLock {
            if (!Files.exists(credentialsPath) && !Files.isSymbolicLink(credentialsPath)) {
                return@withWriteLock false
            }

            PosixFileSecurity.requireOwnerOnlyPermissions(credentialsPath)
            val existing = readCredentialsFile()
            if (profileName !in existing.profiles) {
                return@withWriteLock false
            }

            val updatedProfiles = LinkedHashMap(existing.profiles)
            updatedProfiles.remove(profileName)
            val encoded = YamlCodec.encode(CredentialsFileYaml.serializer(), CredentialsFileYaml(updatedProfiles))
            AtomicFileWriter.writeUtf8(credentialsPath, encoded, ownerOnly = true)
            true
        }
    }

    private fun <T> withWriteLock(block: () -> T): T {
        val normalized = credentialsPath.toAbsolutePath().normalize()
        val parent =
            normalized.parent
                ?: throw RuntimeJksException("Credentials path '$credentialsPath' has no parent directory")
        val lockPath = parent.resolve(".${normalized.fileName}.lock")
        val jvmMutex = IN_PROCESS_LOCKS.computeIfAbsent(lockPath) { Any() }
        return synchronized(jvmMutex) {
            try {
                Files.createDirectories(parent)
                FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
                    channel.lock().use {
                        block()
                    }
                }
            } catch (e: IOException) {
                throw RuntimeJksException("Failed to acquire credentials lock for '$normalized': ${e.message}", e)
            }
        }
    }

    /**
     * Extra check invoked by `jks auth login` (`AUTH-01`): verifies that [credentialsPath]
     * is neither inside a project `.git` tree nor tracked by git (`git ls-files --error-unmatch`).
     */
    fun verifySafeForLogin(processRunner: ProcessRunner = JvmProcessRunner()) {
        verifyOutsideGitRepo()

        val normalized = credentialsPath.toAbsolutePath().normalize()
        val parent = normalized.parent ?: return
        if (!Files.isDirectory(parent)) return

        val result =
            try {
                processRunner.run(
                    listOf("git", "ls-files", "--error-unmatch", normalized.toString()),
                    workingDir = parent.toString(),
                )
            } catch (_: RuntimeJksException) {
                return // git not installed
            }

        if (result.exitCode == 0) {
            throw AuthException(
                "Refusing to write credentials to '$normalized': path is tracked by git",
            )
        }
    }

    /**
     * Fast filesystem check (no git subprocess): refuses if any parent directory below `$HOME`
     * (or below filesystem root when outside `$HOME`) contains a `.git` directory or file.
     * Checks both logical and canonical (`toRealPath`) parent chains so symlinked parent
     * directories pointing into a git repository cannot bypass the guard.
     */
    internal fun verifyOutsideGitRepo() {
        val normalizedPath = credentialsPath.toAbsolutePath().normalize()
        val normalizedHome = homeDir.toAbsolutePath().normalize()

        checkParentChainForGit(
            startDir = normalizedPath.parent,
            stopAtHome = normalizedHome,
            displayPath = normalizedPath,
        )

        var existingAncestor = normalizedPath.parent
        while (existingAncestor != null && !Files.exists(existingAncestor)) {
            existingAncestor = existingAncestor.parent
        }
        if (existingAncestor != null) {
            val realAncestor = runCatching { existingAncestor.toRealPath() }.getOrNull()
            val realHome =
                if (Files.exists(normalizedHome)) {
                    runCatching { normalizedHome.toRealPath() }.getOrNull() ?: normalizedHome
                } else {
                    normalizedHome
                }
            if (realAncestor != null && realAncestor != existingAncestor) {
                checkParentChainForGit(
                    startDir = realAncestor,
                    stopAtHome = realHome,
                    displayPath = normalizedPath,
                )
            }
        }
    }

    private fun checkParentChainForGit(
        startDir: Path?,
        stopAtHome: Path,
        displayPath: Path,
    ) {
        val underHome = startDir != null && startDir.startsWith(stopAtHome)
        var dir = startDir
        while (dir != null) {
            if (underHome && dir == stopAtHome) {
                // Stop before $HOME itself so bare/dotfile $HOME/.git setups are not falsely rejected.
                break
            }
            if (dir.parent == null) {
                // Stop at filesystem root.
                break
            }
            if (Files.exists(dir.resolve(".git"))) {
                throw AuthException(
                    "Refusing to access credentials at '$displayPath': " +
                        "found '.git' in parent directory '$dir'. Store credentials outside git repositories.",
                )
            }
            dir = dir.parent
        }
    }

    private fun readCredentialsFile(): CredentialsFileYaml {
        val text = FileIo.readUtf8(credentialsPath)
        val hasContent =
            text.lineSequence().any { line ->
                val trimmed = line.trim()
                trimmed.isNotEmpty() && !trimmed.startsWith("#")
            }
        if (!hasContent) {
            return CredentialsFileYaml()
        }
        return try {
            YamlCodec.decode(
                CredentialsFileYaml.serializer(),
                text,
                sourceName = credentialsPath.toString(),
                strict = true,
            )
        } catch (_: UsageException) {
            // Do not echo raw YAML parse details that could include token content.
            throw AuthException("Failed to parse credentials file '$credentialsPath': invalid YAML schema")
        }
    }

    companion object {
        const val CREDENTIALS_ENV: String = "JKS_CREDENTIALS"
        private val IN_PROCESS_LOCKS = ConcurrentHashMap<Path, Any>()

        fun defaultPath(
            configDir: Path,
            env: Map<String, String> = System.getenv(),
        ): Path {
            val override = env[CREDENTIALS_ENV]?.takeIf { it.isNotBlank() }
            return if (override != null) {
                Path.of(override).toAbsolutePath().normalize()
            } else {
                configDir.toAbsolutePath().normalize().resolve("credentials.yaml")
            }
        }
    }
}

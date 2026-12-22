package io.jnkscli.os

import io.jnkscli.core.io.AtomicFileWriter
import io.jnkscli.core.io.FileIo
import io.jnkscli.core.io.OwnerOnlyFileSecurity
import io.jnkscli.core.io.YamlCodec
import io.jnkscli.core.model.AuthException
import io.jnkscli.core.model.Credential
import io.jnkscli.core.model.CredentialStore
import io.jnkscli.core.model.IdentifierRules
import io.jnkscli.core.model.Origin
import io.jnkscli.core.model.ProcessRunner
import io.jnkscli.core.model.RuntimeJnksException
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.UsageException
import io.jnkscli.core.text.nullIfBlank
import kotlinx.serialization.Serializable
import java.nio.file.Path
import kotlin.io.path.isDirectory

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
 * File-backed [CredentialStore] (`~/.config/jnks/credentials.yaml`, overridable via `JNKS_CREDENTIALS`).
 *
 * Enforces `AUTH-01` and `AUTH-07` invariants:
 * - Owner-only permissions (`0600` on POSIX / owner-only NTFS ACL on Windows) & symlink refusal.
 * - Fast parent-walk `.git` guard below `$HOME` (zero `git` subprocess overhead on normal calls).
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

        if (!credentialsPath.existsOrSymlink()) {
            return null
        }

        OwnerOnlyFileSecurity.requireOwnerOnlyPermissions(credentialsPath)
        val entry = readCredentialsFile().profiles[profileName] ?: return null
        return Credential.parseAndVerifyOrigin(
            profileName = profileName,
            rawOrigin = entry.origin,
            expectedOrigin = expectedOrigin,
            token = entry.token,
        )
    }

    override fun save(
        profileName: String,
        credential: Credential,
    ) {
        IdentifierRules.validateProfileName(profileName)
        verifyOutsideGitRepo()

        GitRepoGuard.withFileLock(credentialsPath) {
            val existing =
                if (credentialsPath.existsOrSymlink()) {
                    OwnerOnlyFileSecurity.requireOwnerOnlyPermissions(credentialsPath)
                    readCredentialsFile()
                } else {
                    CredentialsFileYaml()
                }

            val updatedEntry = CredentialEntryYaml(origin = credential.origin.canonical(), token = credential.token)
            val updatedProfiles = existing.profiles + (profileName to updatedEntry)
            val encoded = YamlCodec.encode(CredentialsFileYaml.serializer(), CredentialsFileYaml(updatedProfiles))
            AtomicFileWriter.writeUtf8(credentialsPath, encoded, ownerOnly = true)
        }
    }

    override fun delete(profileName: String): Boolean {
        IdentifierRules.validateProfileName(profileName)
        verifyOutsideGitRepo()

        return GitRepoGuard.withFileLock(credentialsPath) {
            if (!credentialsPath.existsOrSymlink()) {
                return@withFileLock false
            }

            OwnerOnlyFileSecurity.requireOwnerOnlyPermissions(credentialsPath)
            val existing = readCredentialsFile()
            if (profileName !in existing.profiles) {
                return@withFileLock false
            }

            val updatedProfiles = existing.profiles - profileName
            val encoded = YamlCodec.encode(CredentialsFileYaml.serializer(), CredentialsFileYaml(updatedProfiles))
            AtomicFileWriter.writeUtf8(credentialsPath, encoded, ownerOnly = true)
            true
        }
    }

    /**
     * Extra check invoked by `jnks auth login` (`AUTH-01`): verifies that [credentialsPath]
     * is neither inside a project `.git` tree nor tracked by git (`git ls-files --error-unmatch`).
     */
    fun verifySafeForLogin(processRunner: ProcessRunner = JvmProcessRunner()) {
        verifyOutsideGitRepo()

        val normalized = credentialsPath.toAbsolutePath().normalize()
        val parent = normalized.parent ?: return
        if (!parent.isDirectory()) return

        val result =
            try {
                processRunner.run(
                    listOf("git", "ls-files", "--error-unmatch", normalized.toString()),
                    workingDir = parent.toString(),
                )
            } catch (_: RuntimeJnksException) {
                return // git not installed
            }

        if (result.exitCode == 0) {
            throw AuthException(
                "Refusing to write credentials to '$normalized': path is tracked by git",
            )
        }
    }

    internal fun verifyOutsideGitRepo() = GitRepoGuard.verifyOutsideGitRepo(credentialsPath, homeDir)

    private fun readCredentialsFile(): CredentialsFileYaml {
        val text = FileIo.readUtf8(credentialsPath)
        if (!YamlCodec.hasContent(text)) {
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
        const val CREDENTIALS_ENV: String = "JNKS_CREDENTIALS"

        fun defaultPath(
            configDir: Path,
            env: Map<String, String> = System.getenv(),
        ): Path {
            val override = env[CREDENTIALS_ENV].nullIfBlank()
            return if (override != null) {
                Path.of(override).toAbsolutePath().normalize()
            } else {
                configDir.toAbsolutePath().normalize().resolve("credentials.yaml")
            }
        }
    }
}

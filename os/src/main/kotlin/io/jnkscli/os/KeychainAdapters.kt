package io.jnkscli.os

import io.jnkscli.core.io.AtomicFileWriter
import io.jnkscli.core.io.FileIo
import io.jnkscli.core.io.OwnerOnlyFileSecurity
import io.jnkscli.core.model.AuthException
import io.jnkscli.core.model.ProcessResult
import io.jnkscli.core.model.ProcessRunner
import io.jnkscli.core.model.RuntimeJnksException
import io.jnkscli.core.model.Spec
import io.jnkscli.core.text.trimmedOrNull
import java.nio.file.Path
import kotlin.io.path.deleteIfExists

private const val KEYCHAIN_SERVICE_NAME = "jnkscli"

private fun runKeychainProcess(
    processRunner: ProcessRunner,
    command: List<String>,
    timeoutMillis: Long,
    errorPrefix: String,
    stdin: String? = null,
): ProcessResult =
    try {
        if (stdin != null) {
            processRunner.runWithInput(command, stdin = stdin, timeoutMillis = timeoutMillis)
        } else {
            processRunner.run(command, timeoutMillis = timeoutMillis)
        }
    } catch (e: RuntimeJnksException) {
        throw AuthException("$errorPrefix: ${e.message}", e)
    }

@Spec("AUTH-08")
internal class MacOsKeychainAdapter(
    private val processRunner: ProcessRunner,
    private val timeoutMillis: Long,
) : NativeKeychainAdapter {
    override fun readEncoded(profileName: String): String? {
        val result =
            runKeychainProcess(
                processRunner = processRunner,
                command = listOf(SECURITY_BIN, "find-generic-password", "-a", profileName, "-s", KEYCHAIN_SERVICE_NAME, "-w"),
                timeoutMillis = timeoutMillis,
                errorPrefix = "Unable to read macOS Keychain entry for '$profileName'",
            )
        return when (result.exitCode) {
            0 -> result.stdout.trimmedOrNull()
            ITEM_NOT_FOUND_EXIT -> null
            else -> throw AuthException("Failed to read macOS Keychain entry for '$profileName' (exit ${result.exitCode})")
        }
    }

    override fun writeEncoded(
        profileName: String,
        encodedPayload: String,
    ) {
        // Stream via `security -i` stdin so the encoded secret never appears in process argv (`ps`).
        val stdinScript =
            """add-generic-password -U -a "$profileName" -s "$KEYCHAIN_SERVICE_NAME" -w "$encodedPayload" """.trimEnd() + "\n"
        val result =
            runKeychainProcess(
                processRunner = processRunner,
                command = listOf(SECURITY_BIN, "-i"),
                timeoutMillis = timeoutMillis,
                errorPrefix = "Unable to write macOS Keychain entry for '$profileName'",
                stdin = stdinScript,
            )
        if (result.exitCode != 0) {
            throw AuthException("Failed to save macOS Keychain entry for '$profileName' (exit ${result.exitCode})")
        }
    }

    override fun deleteEntry(profileName: String): Boolean {
        val result =
            runKeychainProcess(
                processRunner = processRunner,
                command = listOf(SECURITY_BIN, "delete-generic-password", "-a", profileName, "-s", KEYCHAIN_SERVICE_NAME),
                timeoutMillis = timeoutMillis,
                errorPrefix = "Unable to delete macOS Keychain entry for '$profileName'",
            )
        return when (result.exitCode) {
            0 -> true
            ITEM_NOT_FOUND_EXIT -> false
            else -> throw AuthException("Failed to delete macOS Keychain entry for '$profileName' (exit ${result.exitCode})")
        }
    }

    private companion object {
        const val SECURITY_BIN = "/usr/bin/security"
        const val ITEM_NOT_FOUND_EXIT = 44
    }
}

@Spec("AUTH-08")
internal class LinuxSecretServiceAdapter(
    private val processRunner: ProcessRunner,
    private val timeoutMillis: Long,
) : NativeKeychainAdapter {
    override fun readEncoded(profileName: String): String? {
        val result =
            runKeychainProcess(
                processRunner = processRunner,
                command = listOf(SECRET_TOOL, "lookup", "--", ATTR_SERVICE, KEYCHAIN_SERVICE_NAME, ATTR_ACCOUNT, profileName),
                timeoutMillis = timeoutMillis,
                errorPrefix = "Unable to read Linux Secret Service entry for '$profileName' (is 'secret-tool' installed?)",
            )
        return when {
            result.exitCode == 0 -> result.stdout.trimmedOrNull()
            result.exitCode == 1 && result.stderr.isBlank() -> null
            else ->
                throw AuthException(
                    "Failed to read Linux Secret Service entry for '$profileName' (exit ${result.exitCode})",
                )
        }
    }

    override fun writeEncoded(
        profileName: String,
        encodedPayload: String,
    ) {
        val result =
            runKeychainProcess(
                processRunner = processRunner,
                command =
                    listOf(
                        SECRET_TOOL,
                        "store",
                        "--label=$KEYCHAIN_SERVICE_NAME:$profileName",
                        "--",
                        ATTR_SERVICE,
                        KEYCHAIN_SERVICE_NAME,
                        ATTR_ACCOUNT,
                        profileName,
                    ),
                timeoutMillis = timeoutMillis,
                errorPrefix = "Unable to write Linux Secret Service entry for '$profileName' (is 'secret-tool' installed?)",
                stdin = encodedPayload,
            )
        if (result.exitCode != 0) {
            throw AuthException(
                "Failed to save Linux Secret Service entry for '$profileName' (exit ${result.exitCode})",
            )
        }
    }

    override fun deleteEntry(profileName: String): Boolean {
        if (readEncoded(profileName) == null) return false
        val result =
            runKeychainProcess(
                processRunner = processRunner,
                command = listOf(SECRET_TOOL, "clear", "--", ATTR_SERVICE, KEYCHAIN_SERVICE_NAME, ATTR_ACCOUNT, profileName),
                timeoutMillis = timeoutMillis,
                errorPrefix = "Unable to delete Linux Secret Service entry for '$profileName' (is 'secret-tool' installed?)",
            )
        if (result.exitCode != 0) {
            throw AuthException(
                "Failed to delete Linux Secret Service entry for '$profileName' (exit ${result.exitCode})",
            )
        }
        return true
    }

    private companion object {
        const val SECRET_TOOL = "secret-tool"
        const val ATTR_SERVICE = "service"
        const val ATTR_ACCOUNT = "account"
    }
}

@Spec("AUTH-08")
internal class WindowsDpapiKeychainAdapter(
    configDir: Path,
    private val homeDir: Path,
    private val processRunner: ProcessRunner,
    private val timeoutMillis: Long,
) : NativeKeychainAdapter {
    private val keychainDir: Path = configDir.toAbsolutePath().normalize().resolve(".keychain")

    override fun readEncoded(profileName: String): String? {
        val blobPath = entryPath(profileName)
        GitRepoGuard.verifyOutsideGitRepo(blobPath, homeDir)
        if (!blobPath.existsOrSymlink()) return null
        OwnerOnlyFileSecurity.requireOwnerOnlyPermissions(blobPath)
        val cipherBase64 = FileIo.readUtf8(blobPath).trimmedOrNull() ?: return null

        val result = runDpapi(DPAPI_UNPROTECT_SCRIPT, "$profileName\n$cipherBase64", profileName, "decrypt")
        if (result.exitCode != 0) {
            throw AuthException("Failed to decrypt Windows DPAPI credential for '$profileName' (exit ${result.exitCode})")
        }
        return result.stdout.trimmedOrNull()
    }

    override fun writeEncoded(
        profileName: String,
        encodedPayload: String,
    ) {
        val blobPath = entryPath(profileName)
        GitRepoGuard.verifyOutsideGitRepo(blobPath, homeDir)
        GitRepoGuard.withFileLock(blobPath) {
            if (blobPath.existsOrSymlink()) {
                OwnerOnlyFileSecurity.requireOwnerOnlyPermissions(blobPath)
            }
            val result = runDpapi(DPAPI_PROTECT_SCRIPT, "$profileName\n$encodedPayload", profileName, "encrypt")
            val cipherBase64 = result.stdout.trimmedOrNull()
            if (result.exitCode != 0 || cipherBase64 == null) {
                throw AuthException("Failed to encrypt Windows DPAPI credential for '$profileName' (exit ${result.exitCode})")
            }
            AtomicFileWriter.writeUtf8(blobPath, "$cipherBase64\n", ownerOnly = true)
        }
    }

    override fun deleteEntry(profileName: String): Boolean {
        val blobPath = entryPath(profileName)
        GitRepoGuard.verifyOutsideGitRepo(blobPath, homeDir)
        return GitRepoGuard.withFileLock(blobPath) {
            if (!blobPath.existsOrSymlink()) {
                return@withFileLock false
            }
            OwnerOnlyFileSecurity.requireOwnerOnlyPermissions(blobPath)
            blobPath.deleteIfExists()
        }
    }

    private fun entryPath(profileName: String): Path = keychainDir.resolve("$profileName.dpapi")

    private fun runDpapi(
        script: String,
        stdin: String,
        profileName: String,
        action: String,
    ): ProcessResult =
        runKeychainProcess(
            processRunner = processRunner,
            command = WindowsExecutableResolver.buildPowerShellCommand(script),
            timeoutMillis = timeoutMillis,
            errorPrefix = "Unable to $action Windows DPAPI credential for '$profileName'",
            stdin = stdin,
        )

    private companion object {
        val DPAPI_PROTECT_SCRIPT: String =
            $$"""
            $ErrorActionPreference = 'Stop'
            Add-Type -AssemblyName System.Security
            $reader = New-Object System.IO.StreamReader([Console]::OpenStandardInput(), [System.Text.Encoding]::UTF8)
            $profileLine = $reader.ReadLine()
            if ($null -eq $profileLine) { throw 'Missing profile name' }
            $profileName = $profileLine.Trim()
            $plain = $reader.ReadToEnd().Trim()
            $entropy = [Text.Encoding]::UTF8.GetBytes('jnkscli:' + $profileName)
            $bytes = [Text.Encoding]::UTF8.GetBytes($plain)
            $protected = [Security.Cryptography.ProtectedData]::Protect($bytes, $entropy, [Security.Cryptography.DataProtectionScope]::CurrentUser)
            [Console]::Out.Write([Convert]::ToBase64String($protected))
            """.trimIndent()

        val DPAPI_UNPROTECT_SCRIPT: String =
            $$"""
            $ErrorActionPreference = 'Stop'
            Add-Type -AssemblyName System.Security
            $reader = New-Object System.IO.StreamReader([Console]::OpenStandardInput(), [System.Text.Encoding]::UTF8)
            $profileLine = $reader.ReadLine()
            if ($null -eq $profileLine) { throw 'Missing profile name' }
            $profileName = $profileLine.Trim()
            $cipher = [Convert]::FromBase64String($reader.ReadToEnd().Trim())
            $entropy = [Text.Encoding]::UTF8.GetBytes('jnkscli:' + $profileName)
            $plain = [Security.Cryptography.ProtectedData]::Unprotect($cipher, $entropy, [Security.Cryptography.DataProtectionScope]::CurrentUser)
            $out = [Console]::OpenStandardOutput()
            $out.Write($plain, 0, $plain.Length)
            $out.Flush()
            """.trimIndent()
    }
}

internal data object UnsupportedKeychainAdapter : NativeKeychainAdapter {
    private const val UNSUPPORTED_MESSAGE =
        "OS keychain storage is not supported on this platform; use credential_store: file or token_cmd"

    override fun readEncoded(profileName: String): String = throw AuthException(UNSUPPORTED_MESSAGE)

    override fun writeEncoded(
        profileName: String,
        encodedPayload: String,
    ): Unit = throw AuthException(UNSUPPORTED_MESSAGE)

    override fun deleteEntry(profileName: String): Boolean = throw AuthException(UNSUPPORTED_MESSAGE)
}

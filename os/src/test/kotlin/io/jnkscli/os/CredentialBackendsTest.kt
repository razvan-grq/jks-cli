package io.jnkscli.os

import io.jnkscli.core.io.AtomicFileWriter
import io.jnkscli.core.io.OwnerOnlyFileSecurity
import io.jnkscli.core.model.AuthException
import io.jnkscli.core.model.Credential
import io.jnkscli.core.model.CredentialBackend
import io.jnkscli.core.model.Origin
import io.jnkscli.core.model.ProcessResult
import io.jnkscli.core.model.ProcessRunner
import io.jnkscli.core.model.RuntimeJnksException
import io.jnkscli.core.model.Spec
import java.nio.file.Files
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Spec("AUTH-08", "AUTH-01")
class CredentialBackendsTest {
    private val workOrigin = Origin.parse("https://jenkins.example.com")
    private val otherOrigin = Origin.parse("https://evil.example.net")

    private data class RecordedInvocation(
        val command: List<String>,
        val stdin: String?,
    )

    private class ScriptedProcessRunner(
        private val handler: (List<String>, String?) -> ProcessResult,
    ) : ProcessRunner {
        val invocations = mutableListOf<RecordedInvocation>()

        override fun run(
            command: List<String>,
            workingDir: String?,
            timeoutMillis: Long,
        ): ProcessResult {
            invocations += RecordedInvocation(command, null)
            return handler(command, null)
        }

        override fun runWithInput(
            command: List<String>,
            stdin: String,
            workingDir: String?,
            timeoutMillis: Long,
        ): ProcessResult {
            invocations += RecordedInvocation(command, stdin)
            return handler(command, stdin)
        }
    }

    @Test
    fun `token_cmd loads trimmed token, defensively copies command, and rejects errors or multiline tokens`() {
        val mutableArgs = mutableListOf("op", "read", "op://Eng/Jenkins/token")
        val backend = CredentialBackend.TokenCommand(mutableArgs)
        mutableArgs.clear()
        assertEquals(listOf("op", "read", "op://Eng/Jenkins/token"), backend.command)

        val runner =
            ScriptedProcessRunner { cmd, _ ->
                assertEquals(listOf("op", "read", "op://Eng/Jenkins/token"), cmd)
                ProcessResult(0, "  tok-from-op-123\n", "")
            }
        val store = TokenCommandCredentialStore(backend, runner)
        val loaded = store.load("work", workOrigin)
        assertEquals(Credential(workOrigin, "tok-from-op-123"), loaded)

        assertFailsWith<AuthException> { Credential(workOrigin, "bad\ntoken") }

        val failingRunner = ScriptedProcessRunner { _, _ -> ProcessResult(1, "secret-should-not-leak", "err") }
        val failEx =
            assertFailsWith<AuthException> {
                TokenCommandCredentialStore(listOf("op", "read", "x"), failingRunner).load("work", workOrigin)
            }
        assertFalse(failEx.message.contains("secret-should-not-leak"))

        val multilineRunner = ScriptedProcessRunner { _, _ -> ProcessResult(0, "line1\nline2\n", "") }
        assertFailsWith<AuthException> {
            TokenCommandCredentialStore(listOf("op", "read", "x"), multilineRunner).load("work", workOrigin)
        }

        val missingBinaryRunner = ScriptedProcessRunner { _, _ -> throw RuntimeJnksException("not found") }
        assertFailsWith<AuthException> {
            TokenCommandCredentialStore(listOf("missing-bin"), missingBinaryRunner).load("work", workOrigin)
        }
    }

    @Test
    fun `macOS keychain streams secret via stdin, enforces origin binding, and supports delete`() {
        val stored = mutableMapOf<String, String>()
        val runner =
            ScriptedProcessRunner { cmd, stdin ->
                when {
                    cmd == listOf("/usr/bin/security", "-i") -> {
                        val line = requireNotNull(stdin).trim()
                        val parts = line.split(" ").map { it.removeSurrounding("\"") }
                        val account = parts[parts.indexOf("-a") + 1]
                        val payload = parts[parts.indexOf("-w") + 1]
                        stored[account] = payload
                        ProcessResult(0, "", "")
                    }

                    cmd.getOrNull(1) == "find-generic-password" -> {
                        val account = cmd[cmd.indexOf("-a") + 1]
                        val value = stored[account]
                        if (value != null) ProcessResult(0, "$value\n", "") else ProcessResult(44, "", "not found")
                    }

                    cmd.getOrNull(1) == "delete-generic-password" -> {
                        val account = cmd[cmd.indexOf("-a") + 1]
                        if (stored.remove(account) != null) ProcessResult(0, "", "") else ProcessResult(44, "", "not found")
                    }

                    else -> ProcessResult(1, "", "unexpected $cmd")
                }
            }

        val tempDir = Files.createTempDirectory("jnks-macos-kc")
        try {
            val store = OsKeychainCredentialStore(tempDir, runner, platform = KeychainPlatform.MACOS)
            assertNull(store.load("work", workOrigin))

            store.save("work", Credential(workOrigin, "mac-secret-999"))
            val saveCall = runner.invocations.first { it.command == listOf("/usr/bin/security", "-i") }
            assertFalse(saveCall.command.any { "mac-secret-999" in it })
            assertTrue(saveCall.stdin != null)

            assertEquals(Credential(workOrigin, "mac-secret-999"), store.load("work", workOrigin))
            assertFailsWith<AuthException> { store.load("work", otherOrigin) }
            assertTrue(store.delete("work"))
            assertFalse(store.delete("work"))
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `Linux secret-tool and Windows DPAPI round-trip over stdin and enforce origin binding`() {
        val linuxVault = mutableMapOf<String, String>()
        val linuxRunner =
            ScriptedProcessRunner { cmd, stdin ->
                when (cmd.getOrNull(1)) {
                    "store" -> {
                        linuxVault[cmd.last()] = requireNotNull(stdin)
                        ProcessResult(0, "", "")
                    }

                    "lookup" -> {
                        val value = linuxVault[cmd.last()]
                        if (value != null) ProcessResult(0, "$value\n", "") else ProcessResult(1, "", "")
                    }

                    "clear" -> {
                        linuxVault.remove(cmd.last())
                        ProcessResult(0, "", "")
                    }

                    else -> ProcessResult(1, "", "unexpected")
                }
            }

        val tempDir = Files.createTempDirectory("jnks-kc-multi")
        try {
            val linuxStore = OsKeychainCredentialStore(tempDir, linuxRunner, platform = KeychainPlatform.LINUX)
            assertNull(linuxStore.load("work", workOrigin))
            linuxStore.save("work", Credential(workOrigin, "linux-tok-42"))
            assertEquals(Credential(workOrigin, "linux-tok-42"), linuxStore.load("work", workOrigin))
            assertFailsWith<AuthException> { linuxStore.load("work", otherOrigin) }
            assertTrue(linuxStore.delete("work"))
            assertFalse(linuxStore.delete("work"))

            val winRunner =
                ScriptedProcessRunner { cmd, stdin ->
                    val input = requireNotNull(stdin)
                    val lines = input.split("\n", limit = 2)
                    val payload = lines[1]
                    if (cmd.any { "ProtectedData]::Protect" in it }) {
                        ProcessResult(0, Base64.getEncoder().encodeToString("ENC:$payload".toByteArray()), "")
                    } else {
                        val decoded = String(Base64.getDecoder().decode(payload))
                        ProcessResult(0, decoded.removePrefix("ENC:"), "")
                    }
                }
            val winStore = OsKeychainCredentialStore(tempDir, winRunner, platform = KeychainPlatform.WINDOWS, homeDir = tempDir)
            assertNull(winStore.load("work", workOrigin))
            winStore.save("work", Credential(workOrigin, "win-tok-77"))
            assertTrue(Files.isRegularFile(tempDir.resolve(".keychain/work.dpapi")))
            assertEquals(Credential(workOrigin, "win-tok-77"), winStore.load("work", workOrigin))
            assertTrue(winRunner.invocations.size >= 2)
            for (invocation in winRunner.invocations) {
                assertTrue(invocation.command.contains("-Command"))
                assertTrue(invocation.command.none { "win-tok-77" in it })
                val script = invocation.command.last()
                assertTrue(script.startsWith("\$ErrorActionPreference = 'Stop'"), script)
                assertTrue("'jnkscli:'" in script, script)
                assertTrue("StreamReader([Console]::OpenStandardInput(), [System.Text.Encoding]::UTF8)" in script, script)
                assertFalse('"' in script, "DPAPI script must not contain double quotes: $script")
            }
            val unprotectScript = winRunner.invocations.last().command.last()
            assertTrue("[Console]::OpenStandardOutput()" in unprotectScript, unprotectScript)
            assertFailsWith<AuthException> { winStore.load("work", otherOrigin) }
            assertTrue(winStore.delete("work"))
            assertFalse(winStore.delete("work"))

            // Windows DPAPI adapter refuses git repositories just like FileCredentialStore.
            val repoDir = Files.createDirectories(tempDir.resolve("repo"))
            Files.createDirectories(repoDir.resolve(".git"))
            val inRepoStore =
                OsKeychainCredentialStore(
                    configDir = repoDir.resolve("cfg"),
                    processRunner = winRunner,
                    platform = KeychainPlatform.WINDOWS,
                    homeDir = tempDir,
                )
            assertFailsWith<AuthException> { inRepoStore.save("work", Credential(workOrigin, "tok")) }

            val unsupported = OsKeychainCredentialStore(tempDir, linuxRunner, platform = KeychainPlatform.UNSUPPORTED)
            assertFailsWith<AuthException> { unsupported.load("work", workOrigin) }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `detects platforms, rejects malformed payloads, and handles adapter error and symlink paths`() {
        assertEquals(KeychainPlatform.MACOS, KeychainPlatform.detect("Mac OS X"))
        assertEquals(KeychainPlatform.MACOS, KeychainPlatform.detect("Darwin"))
        assertEquals(KeychainPlatform.WINDOWS, KeychainPlatform.detect("Windows 11"))
        assertEquals(KeychainPlatform.LINUX, KeychainPlatform.detect("Linux"))
        assertEquals(KeychainPlatform.UNSUPPORTED, KeychainPlatform.detect("FreeBSD"))

        // OriginBoundPayload malformed inputs
        assertFailsWith<AuthException> { OriginBoundPayload.decodeAndVerify("work", workOrigin, "!!!not-base64!!!") }
        assertFailsWith<AuthException> {
            OriginBoundPayload.decodeAndVerify("work", workOrigin, Base64.getEncoder().encodeToString("not-json".toByteArray()))
        }

        val tempDir = Files.createTempDirectory("jnks-kc-errors")
        try {
            // macOS non-44 error exits throw AuthException on read, write, and delete
            val macErrRunner = ScriptedProcessRunner { _, _ -> ProcessResult(36, "", "keychain locked") }
            val macStore = OsKeychainCredentialStore(tempDir, macErrRunner, platform = KeychainPlatform.MACOS)
            assertFailsWith<AuthException> { macStore.load("work", workOrigin) }
            assertFailsWith<AuthException> { macStore.save("work", Credential(workOrigin, "tok")) }
            assertFailsWith<AuthException> { macStore.delete("work") }

            // Linux secret-tool passes `--` and treats exit 1 WITH stderr as an error (not missing)
            val linuxErrRunner = ScriptedProcessRunner { _, _ -> ProcessResult(1, "", "Cannot autolaunch D-Bus") }
            val linuxStore = OsKeychainCredentialStore(tempDir, linuxErrRunner, platform = KeychainPlatform.LINUX)
            assertFailsWith<AuthException> { linuxStore.load("work", workOrigin) }
            assertTrue("--" in linuxErrRunner.invocations.first().command)
            assertFailsWith<AuthException> { linuxStore.save("work", Credential(workOrigin, "tok")) }

            // Windows DPAPI uses absolute powershell.exe path and surfaces encrypt/decrypt failures
            val winErrRunner = ScriptedProcessRunner { _, _ -> ProcessResult(1, "", "DPAPI failure") }
            val winStore = OsKeychainCredentialStore(tempDir, winErrRunner, platform = KeychainPlatform.WINDOWS, homeDir = tempDir)
            assertFailsWith<AuthException> { winStore.save("work", Credential(workOrigin, "tok")) }
            assertTrue(winErrRunner.invocations.first().command.first().endsWith("powershell.exe"))

            // Windows DPAPI refuses symlinked blob file
            val kcDir = Files.createDirectories(tempDir.resolve(".keychain"))
            val target = Files.writeString(tempDir.resolve("target.txt"), "cipher")
            val symLink = kcDir.resolve("linked.dpapi")
            runCatching { Files.createSymbolicLink(symLink, target) }.onSuccess {
                assertFailsWith<AuthException> { winStore.load("linked", workOrigin) }
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `real Windows DPAPI round-trips credential, enforces ACL, origin binding, and profile entropy`() {
        if (KeychainPlatform.detect() != KeychainPlatform.WINDOWS) return

        val tempDir = Files.createTempDirectory("jnks-win-dpapi-live")
        try {
            val store =
                OsKeychainCredentialStore(
                    configDir = tempDir,
                    processRunner = JvmProcessRunner(),
                    platform = KeychainPlatform.WINDOWS,
                    homeDir = tempDir,
                )
            val secretToken = "win-live-dpapi-tok-987654"
            val expected = Credential(workOrigin, secretToken)

            assertNull(store.load("work", workOrigin))

            store.save("work", expected)
            val workBlob = tempDir.resolve(".keychain").resolve("work.dpapi")
            assertTrue(Files.isRegularFile(workBlob))
            OwnerOnlyFileSecurity.requireOwnerOnlyPermissions(workBlob)
            val rawDiskContent = Files.readString(workBlob)
            assertFalse(secretToken in rawDiskContent, "DPAPI blob on disk must not contain plaintext token")

            assertEquals(expected, store.load("work", workOrigin))
            assertFailsWith<AuthException> { store.load("work", otherOrigin) }

            // Copying the encrypted blob to a different profile must fail DPAPI decryption due to profile-scoped entropy.
            val otherBlob = tempDir.resolve(".keychain").resolve("other.dpapi")
            AtomicFileWriter.writeUtf8(otherBlob, rawDiskContent, ownerOnly = true)
            val entropyEx = assertFailsWith<AuthException> { store.load("other", workOrigin) }
            assertTrue("Failed to decrypt Windows DPAPI credential" in entropyEx.message, entropyEx.message)

            assertTrue(store.delete("work"))
            assertFalse(store.delete("work"))
            assertNull(store.load("work", workOrigin))

            // Verify raw non-ASCII UTF-8 bytes survive DPAPI stdin/stdout without OEM code-page corruption.
            val rawAdapter =
                WindowsDpapiKeychainAdapter(
                    configDir = tempDir,
                    homeDir = tempDir,
                    processRunner = JvmProcessRunner(),
                    timeoutMillis = 10_000L,
                )
            val utf8Payload = "héllo-日本語-🚀-token"
            rawAdapter.writeEncoded("utf8-check", utf8Payload)
            assertEquals(utf8Payload, rawAdapter.readEncoded("utf8-check"))
            assertTrue(rawAdapter.deleteEntry("utf8-check"))
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }
}

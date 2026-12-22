package io.jnkscli.cli.milestone2

import com.github.ajalt.clikt.testing.test
import io.jnkscli.cli.CliDependencies
import io.jnkscli.cli.JnksCommand
import io.jnkscli.cli.executeWithExitTrap
import io.jnkscli.core.config.ConfigLoader
import io.jnkscli.core.config.ProfileConfigYaml
import io.jnkscli.core.model.AuthException
import io.jnkscli.core.model.Credential
import io.jnkscli.core.model.CredentialBackend
import io.jnkscli.core.model.CredentialStore
import io.jnkscli.core.model.ExitCode
import io.jnkscli.core.model.Origin
import io.jnkscli.core.model.ProcessResult
import io.jnkscli.core.model.ProcessRunner
import io.jnkscli.core.model.Spec
import io.jnkscli.jenkins.JenkinsClient
import io.jnkscli.jenkins.fixtures.givenJenkins
import io.jnkscli.os.FileCredentialStore
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Spec("AUTH-08", "AUTH-05", "AUTH-06")
class AuthBackendsIntegrationTest {
    private class InMemoryKeychainStore : CredentialStore {
        val entries = mutableMapOf<String, Credential>()

        override fun load(
            profileName: String,
            expectedOrigin: Origin,
        ): Credential? {
            val stored = entries[profileName] ?: return null
            if (stored.origin != expectedOrigin) {
                throw AuthException("Origin mismatch for '$profileName': expected $expectedOrigin, got ${stored.origin}")
            }
            return stored
        }

        override fun save(
            profileName: String,
            credential: Credential,
        ) {
            entries[profileName] = credential
        }

        override fun delete(profileName: String): Boolean = entries.remove(profileName) != null
    }

    @Test
    fun `auth status works with token_cmd and auth login refuses saving to token_cmd profile`() {
        val tempDir = Files.createTempDirectory("jnks-auth-token-cmd")
        try {
            val configDir = tempDir.resolve("config")
            ConfigLoader.saveProfile(
                configDir,
                "vaulted",
                ProfileConfigYaml(
                    url = "https://jenkins.example.com",
                    user = "jdoe",
                    tokenCmd = listOf("op", "read", "op://Eng/Jenkins/token"),
                ),
            )
            ConfigLoader.setDefaultProfile(configDir, "vaulted")

            val mock =
                givenJenkins {
                    requireAuth("jdoe", "dynamic-vault-token")
                    whoAmI("jdoe", authenticated = true)
                }
            val runner =
                object : ProcessRunner {
                    override fun run(
                        command: List<String>,
                        workingDir: String?,
                        timeoutMillis: Long,
                    ): ProcessResult =
                        if (command == listOf("op", "read", "op://Eng/Jenkins/token")) {
                            ProcessResult(0, "dynamic-vault-token\n", "")
                        } else {
                            ProcessResult(128, "", "not a git repo")
                        }
                }
            val deps =
                CliDependencies(
                    configDirProvider = { configDir },
                    envProvider = { emptyMap() },
                    processRunner = runner,
                    credentialStoreFactory = { dir -> FileCredentialStore(dir.resolve("credentials.yaml"), homeDir = tempDir) },
                    clientFactory = { cfg -> JenkinsClient(cfg, engine = mock.engine) },
                )

            val statusRes = JnksCommand(deps).test(listOf("auth", "status", "--json"))
            assertEquals(0, statusRes.statusCode, statusRes.stderr)
            assertTrue(statusRes.stdout.contains("\"authenticated\": true"))

            val loginExit = executeWithExitTrap(JnksCommand(deps), arrayOf("auth", "login", "-P", "vaulted"))
            assertEquals(ExitCode.USAGE_OR_VALIDATION.code, loginExit)
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `auth login --store keychain persists profile as keychain and works through status and logout`() {
        val tempDir = Files.createTempDirectory("jnks-auth-keychain")
        try {
            val configDir = tempDir.resolve("config")
            val keychain = InMemoryKeychainStore()
            val mock =
                givenJenkins {
                    requireAuth("jdoe", "kc-secret-123")
                    whoAmI("jdoe", authenticated = true)
                }
            val answers = ArrayDeque(listOf("https://jenkins.example.com", "jdoe"))
            val deps =
                CliDependencies(
                    configDirProvider = { configDir },
                    envProvider = { emptyMap() },
                    credentialStoreFactory = { dir -> FileCredentialStore(dir.resolve("credentials.yaml"), homeDir = tempDir) },
                    keychainStoreFactory = { _, _ -> keychain },
                    clientFactory = { cfg -> JenkinsClient(cfg, engine = mock.engine) },
                    lineReader = { answers.removeFirstOrNull() },
                    passwordReader = { "kc-secret-123" },
                )

            val loginRes = JnksCommand(deps).test(listOf("auth", "login", "-P", "work", "--store", "keychain"))
            assertEquals(0, loginRes.statusCode, loginRes.stderr)
            assertTrue(loginRes.stdout.contains("OS keychain"))
            assertFalse(Files.exists(configDir.resolve("credentials.yaml")))
            assertEquals("kc-secret-123", keychain.entries["work"]?.token)

            val statusRes = JnksCommand(deps).test(listOf("auth", "status", "-P", "work", "--quiet"))
            assertEquals(0, statusRes.statusCode, statusRes.stderr)
            assertEquals("work jdoe", statusRes.stdout.trim())

            val logoutRes = JnksCommand(deps).test(listOf("auth", "logout", "-P", "work", "--json"))
            assertEquals(0, logoutRes.statusCode, logoutRes.stderr)
            assertTrue(logoutRes.stdout.contains("\"removed\": true"))
            assertFalse("work" in keychain.entries)
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `auth login does not persist profile when keychain save fails, syncs existing --store switch, and logout surfaces corrupt yaml`() {
        val tempDir = Files.createTempDirectory("jnks-auth-wave-a")
        try {
            val configDir = tempDir.resolve("config")
            val mock =
                givenJenkins {
                    requireAuth("jdoe", "tok-123")
                    whoAmI("jdoe", authenticated = true)
                }
            val failingKeychain =
                object : CredentialStore {
                    override fun load(profileName: String, expectedOrigin: Origin): Credential? = null

                    override fun save(profileName: String, credential: Credential) {
                        throw AuthException("Keychain is locked")
                    }

                    override fun delete(profileName: String): Boolean = false
                }
            val answers = ArrayDeque(listOf("https://jenkins.example.com", "jdoe"))
            val failDeps =
                CliDependencies(
                    configDirProvider = { configDir },
                    envProvider = { emptyMap() },
                    credentialStoreFactory = { dir -> FileCredentialStore(dir.resolve("credentials.yaml"), homeDir = tempDir) },
                    keychainStoreFactory = { _, _ -> failingKeychain },
                    clientFactory = { cfg -> JenkinsClient(cfg, engine = mock.engine) },
                    lineReader = { answers.removeFirstOrNull() },
                    passwordReader = { "tok-123" },
                )

            val failExit = executeWithExitTrap(JnksCommand(failDeps), arrayOf("auth", "login", "-P", "fresh", "--store", "keychain"))
            assertEquals(ExitCode.AUTH_FAILED.code, failExit)
            assertFalse(ConfigLoader.hasProfileFile(configDir, "fresh"))

            // Existing file-backed profile switched to keychain via --store persists credential_store: keychain.
            ConfigLoader.saveProfile(configDir, "work", ProfileConfigYaml(url = "https://jenkins.example.com", user = "jdoe"))
            val okKeychain = InMemoryKeychainStore()
            val switchDeps =
                CliDependencies(
                    configDirProvider = { configDir },
                    envProvider = { emptyMap() },
                    credentialStoreFactory = { dir -> FileCredentialStore(dir.resolve("credentials.yaml"), homeDir = tempDir) },
                    keychainStoreFactory = { _, _ -> okKeychain },
                    clientFactory = { cfg -> JenkinsClient(cfg, engine = mock.engine) },
                    passwordReader = { "tok-123" },
                )
            val switchRes = JnksCommand(switchDeps).test(listOf("auth", "login", "-P", "work", "--store", "keychain"))
            assertEquals(0, switchRes.statusCode, switchRes.stderr)
            assertEquals(CredentialBackend.Keychain, ConfigLoader.loadProfile(configDir, "work").credentialBackend)

            // Logout does not swallow corrupt YAML for an existing profile file.
            Files.writeString(configDir.resolve("profiles/broken.yaml"), "url: [unclosed\n")
            val logoutExit = executeWithExitTrap(JnksCommand(switchDeps), arrayOf("auth", "logout", "-P", "broken"))
            assertEquals(ExitCode.USAGE_OR_VALIDATION.code, logoutExit)

            // Non-TTY auth login (passwordReader returns null) fails cleanly with exit 11.
            val nonTtyDeps =
                CliDependencies(
                    configDirProvider = { configDir },
                    envProvider = { emptyMap() },
                    credentialStoreFactory = { dir -> FileCredentialStore(dir.resolve("credentials.yaml"), homeDir = tempDir) },
                    keychainStoreFactory = { _, _ -> okKeychain },
                    clientFactory = { cfg -> JenkinsClient(cfg, engine = mock.engine) },
                    passwordReader = { null },
                )
            val nonTtyExit = executeWithExitTrap(JnksCommand(nonTtyDeps), arrayOf("auth", "login", "-P", "work"))
            assertEquals(ExitCode.AUTH_FAILED.code, nonTtyExit)

            // Switching from token_cmd -> file via `auth login --store file` saves credential & updates profile YAML.
            ConfigLoader.saveProfile(
                configDir,
                "switched",
                ProfileConfigYaml(url = "https://jenkins.example.com", user = "jdoe", tokenCmd = listOf("op", "read", "x")),
            )
            val switchToFileRes = JnksCommand(switchDeps).test(listOf("auth", "login", "-P", "switched", "--store", "file"))
            assertEquals(0, switchToFileRes.statusCode, switchToFileRes.stderr)
            assertEquals(CredentialBackend.File, ConfigLoader.loadProfile(configDir, "switched").credentialBackend)

            // Orphan logout (`profiles/orphan.yaml` absent) with `--store keychain` deletes from keychain.
            okKeychain.save("orphan", Credential(Origin.parse("https://jenkins.example.com"), "orphan-tok"))
            val orphanLogout = JnksCommand(switchDeps).test(listOf("auth", "logout", "-P", "orphan", "--store", "keychain", "--json"))
            assertEquals(0, orphanLogout.statusCode, orphanLogout.stderr)
            assertTrue("\"removed\": true" in orphanLogout.stdout)
            assertFalse("orphan" in okKeychain.entries)

            // ANSI escape sequences in /whoAmI username are stripped in human output (CLI-06).
            val hostileMock =
                givenJenkins {
                    requireAuth("jdoe", "tok-123")
                    whoAmI("jdoe\u001b]52;c;ZXZpbA==\u0007\u001b[2J", authenticated = true)
                }
            val hostileDeps =
                CliDependencies(
                    configDirProvider = { configDir },
                    envProvider = { emptyMap() },
                    credentialStoreFactory = { dir -> FileCredentialStore(dir.resolve("credentials.yaml"), homeDir = tempDir) },
                    keychainStoreFactory = { _, _ -> okKeychain },
                    clientFactory = { cfg -> JenkinsClient(cfg, engine = hostileMock.engine) },
                )
            val hostileStatus = JnksCommand(hostileDeps).test(listOf("auth", "status", "-P", "switched"))
            assertEquals(0, hostileStatus.statusCode, hostileStatus.stderr)
            assertFalse("\u001b" in hostileStatus.stdout)
            assertTrue("jdoe" in hostileStatus.stdout)
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }
}

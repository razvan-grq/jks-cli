package io.jnkscli.os

import io.jnkscli.core.model.AuthException
import io.jnkscli.core.model.Credential
import io.jnkscli.core.model.Origin
import io.jnkscli.core.model.ProcessResult
import io.jnkscli.core.model.ProcessRunner
import io.jnkscli.core.model.Spec
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FileCredentialStoreTest {
    @Test
    fun `saves loads and deletes multiple origin-bound credentials with 0600 permissions`(
        @TempDir tempHome: Path,
    ) {
        val credsPath = tempHome.resolve(".config/jnks/credentials.yaml")
        val store = FileCredentialStore(credsPath, homeDir = tempHome)

        val workOrigin = Origin.parse("https://jenkins.work.example.com")
        val personalOrigin = Origin.parse("https://ci.personal.example.com:8443")

        assertNull(store.load("work", workOrigin))

        store.save("work", Credential(workOrigin, "work-secret-token"))
        store.save("personal", Credential(personalOrigin, "personal-secret-token"))

        if (credsPath.fileSystem.supportedFileAttributeViews().contains("posix")) {
            val perms = Files.getPosixFilePermissions(credsPath).toSet()
            assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), perms)
        }

        val loadedWork = assertNotNull(store.load("work", workOrigin))
        assertEquals("work-secret-token", loadedWork.token)
        assertEquals(workOrigin, loadedWork.origin)

        val loadedPersonal = assertNotNull(store.load("personal", personalOrigin))
        assertEquals("personal-secret-token", loadedPersonal.token)

        assertTrue(store.delete("work"))
        assertFalse(store.delete("work"))
        assertNull(store.load("work", workOrigin))
        assertNotNull(store.load("personal", personalOrigin))
    }

    @Test
    fun `origin mismatch throws AuthException without leaking token`(
        @TempDir tempHome: Path,
    ) {
        val credsPath = tempHome.resolve(".config/jnks/credentials.yaml")
        val store = FileCredentialStore(credsPath, homeDir = tempHome)
        val secret = "super-secret-api-token-999"

        store.save("work", Credential(Origin.parse("https://jenkins.good.example.com"), secret))

        val ex =
            assertFailsWith<AuthException> {
                store.load("work", Origin.parse("https://jenkins.evil.example.com"))
            }
        assertTrue(ex.message.contains("origin mismatch"))
        assertFalse(ex.message.contains(secret))
    }

    @Test
    fun `refuses looser permissions and symlinks`(
        @TempDir tempHome: Path,
    ) {
        val credsPath = tempHome.resolve(".config/jnks/credentials.yaml")
        val store = FileCredentialStore(credsPath, homeDir = tempHome)
        val origin = Origin.parse("https://jenkins.example.com")
        store.save("work", Credential(origin, "tok123"))

        if (credsPath.fileSystem.supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(
                credsPath,
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OTHERS_READ,
                ),
            )
            assertFailsWith<AuthException> { store.load("work", origin) }
            Files.setPosixFilePermissions(
                credsPath,
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            )
        }

        val linkPath = tempDirOrSibling(credsPath, "creds-link.yaml")
        if (tryCreateSymlink(linkPath, credsPath)) {
            val linkStore = FileCredentialStore(linkPath, homeDir = tempHome)
            assertFailsWith<AuthException> { linkStore.load("work", origin) }
        }
    }

    @Test
    fun `fast git guard blocks repo-local credentials below HOME but allows HOME dotfile repo`(
        @TempDir tempHome: Path,
    ) {
        // Case 1: project repo below $HOME with `.git` directory -> BLOCKED
        val projectRepo = tempHome.resolve("projects/my-app")
        Files.createDirectories(projectRepo.resolve(".git"))
        val repoCreds = projectRepo.resolve("sub/credentials.yaml")
        val repoStore = FileCredentialStore(repoCreds, homeDir = tempHome)

        assertFailsWith<AuthException> {
            repoStore.save("work", Credential(Origin.parse("https://jenkins.example.com"), "tok"))
        }

        // Case 2: worktree `.git` file below $HOME -> BLOCKED
        val worktreeRepo = tempHome.resolve("projects/worktree-app")
        Files.createDirectories(worktreeRepo)
        Files.writeString(worktreeRepo.resolve(".git"), "gitdir: /some/where/.git/worktrees/wt\n")
        val wtStore = FileCredentialStore(worktreeRepo.resolve("credentials.yaml"), homeDir = tempHome)
        assertFailsWith<AuthException> {
            wtStore.load("work", Origin.parse("https://jenkins.example.com"))
        }

        // Case 3: dotfile `.git` AT $HOME itself -> ALLOWED (stops before $HOME)
        Files.createDirectories(tempHome.resolve(".git"))
        val homeConfigCreds = tempHome.resolve(".config/jnks/credentials.yaml")
        val homeStore = FileCredentialStore(homeConfigCreds, homeDir = tempHome)
        homeStore.save("work", Credential(Origin.parse("https://jenkins.example.com"), "tok"))
        assertNotNull(homeStore.load("work", Origin.parse("https://jenkins.example.com")))

        // Case 4: symlinked parent directory pointing into a project git repo -> BLOCKED via real-path walk
        val symlinkParent = tempHome.resolve(".config/jnks/repo-link")
        if (tryCreateSymlink(symlinkParent, projectRepo)) {
            val symlinkedCredsStore = FileCredentialStore(symlinkParent.resolve("sub/credentials.yaml"), homeDir = tempHome)
            assertFailsWith<AuthException> {
                symlinkedCredsStore.save("work", Credential(Origin.parse("https://jenkins.example.com"), "tok"))
            }
        }
    }

    @Test
    fun `verifySafeForLogin blocks real git-tracked credentials inside a HOME dotfile repo`(
        @TempDir tempHome: Path,
    ) {
        val runner = JvmProcessRunner()
        fun git(vararg args: String) {
            val res = runner.run(listOf("git") + args, workingDir = tempHome.toString())
            assertEquals(0, res.exitCode, "git ${args.joinToString(" ")} failed: ${res.stderr}")
        }

        git("init")
        val credsPath = tempHome.resolve(".config/jnks/credentials.yaml")
        Files.createDirectories(credsPath.parent)
        Files.writeString(credsPath, "profiles: {}\n")
        git("add", "-f", ".config/jnks/credentials.yaml")

        val store = FileCredentialStore(credsPath, homeDir = tempHome)
        // Fast guard stops at $HOME, so verifySafeForLogin's `git ls-files` must catch the tracked file
        assertFailsWith<AuthException> {
            store.verifySafeForLogin(runner)
        }
    }

    @Test
    fun `verifySafeForLogin blocks git-tracked credentials path`(
        @TempDir tempHome: Path,
    ) {
        val credsPath = tempHome.resolve(".config/jnks/credentials.yaml")
        Files.createDirectories(credsPath.parent)
        val store = FileCredentialStore(credsPath, homeDir = tempHome)

        val trackedRunner =
            object : ProcessRunner {
                override fun run(
                    command: List<String>,
                    workingDir: String?,
                    timeoutMillis: Long,
                ): ProcessResult = ProcessResult(exitCode = 0, stdout = "credentials.yaml\n", stderr = "")
            }

        assertFailsWith<AuthException> {
            store.verifySafeForLogin(trackedRunner)
        }
    }

    @Test
    fun `defaultPath respects JNKS_CREDENTIALS override`(
        @TempDir configDir: Path,
    ) {
        assertEquals(
            configDir.toAbsolutePath().normalize().resolve("credentials.yaml"),
            FileCredentialStore.defaultPath(configDir, emptyMap()),
        )
        val custom = configDir.resolve("custom-creds.yaml")
        assertEquals(
            custom.toAbsolutePath().normalize(),
            FileCredentialStore.defaultPath(configDir, mapOf("JNKS_CREDENTIALS" to custom.toString())),
        )
    }

    @Test
    @Spec("AUTH-07")
    fun `concurrent credential saves preserve every profile entry under file lock`(
        @TempDir tempHome: Path,
    ) {
        val credsPath = tempHome.resolve(".config/jnks/credentials.yaml")
        val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val profiles = (1..4).map { idx -> "profile-$idx" to "https://jenkins-$idx.example.com" }

        val threads =
            profiles.map { (name, url) ->
                Thread {
                    try {
                        val store = FileCredentialStore(credsPath, homeDir = tempHome)
                        store.save(name, Credential(Origin.parse(url), "token-for-$name"))
                    } catch (t: Throwable) {
                        errors.add(t)
                    }
                }
            }
        threads.forEach { it.start() }
        threads.forEach { it.join() }

        assertTrue(errors.isEmpty(), "Expected zero concurrent save errors, got: $errors")
        val reader = FileCredentialStore(credsPath, homeDir = tempHome)
        for ((name, url) in profiles) {
            val loaded = reader.load(name, Origin.parse(url))
            assertNotNull(loaded, "Expected credential for '$name' to survive concurrent saves")
            assertEquals("token-for-$name", loaded.token)
        }
    }

    private fun tempDirOrSibling(
        path: Path,
        siblingName: String,
    ): Path = path.parent.resolve(siblingName)

    private fun tryCreateSymlink(
        link: Path,
        target: Path,
    ): Boolean =
        try {
            Files.createSymbolicLink(link, target)
            true
        } catch (_: UnsupportedOperationException) {
            false
        } catch (_: java.nio.file.FileSystemException) {
            false
        }
}

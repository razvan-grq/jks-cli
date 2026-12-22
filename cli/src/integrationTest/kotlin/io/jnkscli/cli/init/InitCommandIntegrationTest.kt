package io.jnkscli.cli.init

import com.github.ajalt.clikt.testing.test
import io.jnkscli.cli.CliDependencies
import io.jnkscli.cli.JnksCommand
import io.jnkscli.cli.executeWithExitTrap
import io.jnkscli.core.config.ConfigLoader
import io.jnkscli.core.io.FileIo
import io.jnkscli.core.model.ExitCode
import io.jnkscli.core.model.ProcessResult
import io.jnkscli.core.model.ProcessRunner
import io.jnkscli.core.model.RunStatus
import io.jnkscli.core.model.Spec
import io.jnkscli.jenkins.JenkinsClient
import io.jnkscli.jenkins.fixtures.MockJenkinsServer
import io.jnkscli.jenkins.fixtures.givenJenkins
import io.jnkscli.os.FileCredentialStore
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.ArrayDeque
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class InitCommandIntegrationTest {
    private val baseUrl = "https://jenkins.example.com"

    @TempDir
    lateinit var tempDir: Path

    private fun gitRunner(
        remoteUrl: String? = "git@github.com:org/service-a.git",
        branch: String? = "feature/my-change",
    ): ProcessRunner =
        object : ProcessRunner {
            override fun run(
                command: List<String>,
                workingDir: String?,
                timeoutMillis: Long,
            ): ProcessResult {
                val cmd = command.joinToString(" ")
                return when {
                    "token-helper" in cmd -> ProcessResult(0, "dynamic-tok-123\n", "")
                    remoteUrl == null -> ProcessResult(128, "", "not a git repo")
                    "rev-parse --is-inside-work-tree" in cmd -> ProcessResult(0, "true\n", "")
                    "remote" in cmd && "get-url" in cmd -> ProcessResult(0, remoteUrl, "")
                    "remote" in cmd -> ProcessResult(0, "origin\n", "")
                    "branch --show-current" in cmd -> ProcessResult(0, branch.orEmpty(), "")
                    "rev-parse --abbrev-ref @{u}" in cmd -> ProcessResult(128, "", "no upstream")
                    else -> ProcessResult(1, "", "")
                }
            }
        }

    private fun makeDeps(
        configDir: Path,
        mock: MockJenkinsServer,
        answers: List<String>,
        password: String? = "secret-tok",
        isStdinTty: Boolean = true,
        runner: ProcessRunner = gitRunner(),
    ): CliDependencies {
        val queue = ArrayDeque(answers)
        return CliDependencies(
            configDirProvider = { configDir },
            envProvider = { mapOf("USER" to "jdoe") },
            workingDirProvider = { tempDir },
            processRunner = runner,
            credentialStoreFactory = { dir -> FileCredentialStore(dir.resolve("credentials.yaml"), homeDir = tempDir) },
            clientFactory = { cfg -> JenkinsClient(cfg, engine = mock.engine) },
            passwordReader = { password },
            lineReader = { queue.pollFirst() },
            isStdinTty = { isStdinTty },
            isStdoutTty = { false },
        )
    }

    private fun seedWorkProfile(
        configDir: Path,
        extraYaml: String = "",
        withCredentials: Boolean = true,
    ): Path {
        val profilesDir = Files.createDirectories(configDir.resolve("profiles"))
        Files.writeString(configDir.resolve("config.yaml"), "default_profile: work\n")
        val profileFile = profilesDir.resolve("work.yaml")
        Files.writeString(
            profileFile,
            "# Keep this comment\n" +
                "url: $baseUrl\n" +
                "user: jdoe\n" +
                extraYaml,
        )
        if (withCredentials) {
            val creds = configDir.resolve("credentials.yaml")
            Files.writeString(creds, "profiles:\n  work:\n    origin: $baseUrl\n    token: tok-123\n")
            runCatching { Files.setPosixFilePermissions(creds, PosixFilePermissions.fromString("rw-------")) }
        }
        return profileFile
    }

    @Test
    @Spec("CONFIG-07")
    fun `non-interactive init exits 10 immediately with guidance and writes nothing`() {
        val configDir = tempDir.resolve("cfg-nontty")
        val mock = givenJenkins(baseUrl) {}
        val code =
            executeWithExitTrap(
                JnksCommand(makeDeps(configDir, mock, answers = emptyList(), isStdinTty = false)),
                arrayOf("init"),
            )
        assertEquals(ExitCode.USAGE_OR_VALIDATION.code, code)
        assertFalse(Files.exists(configDir))
        assertTrue(mock.recordedRequests.isEmpty())
    }

    @Test
    @Spec("CONFIG-07", "AUTH-05")
    fun `fresh install creates profile, logs in, maps job with triggerable false in both editions`() {
        for (readOnly in listOf(false, true)) {
            val configDir = tempDir.resolve("fresh-$readOnly")
            val mock =
                givenJenkins(baseUrl) {
                    requireAuth("jdoe", "secret-tok")
                    job("Platform/CI-Service-A") {
                        run(42, result = RunStatus.FAILURE, duration = 12.seconds, user = "jdoe")
                    }
                }
            val answers =
                listOf(
                    "", // profile name [work]
                    baseUrl, // Jenkins URL
                    "", // username [jdoe]
                    "$baseUrl/job/Platform/job/CI-Service-A/", // job URL
                    "service-a", // alias
                    "", // accept repo_match [Y/n]
                    "", // repo_match glob
                    "", // save preview [Y/n]
                )
            val res = JnksCommand(makeDeps(configDir, mock, answers), readOnly = readOnly).test(listOf("init"))
            assertEquals(0, res.statusCode, "readOnly=$readOnly stderr=${res.stderr}")
            assertTrue(res.stdout.contains("Recent runs:"))
            assertTrue(res.stdout.contains("Platform/CI-Service-A#42"), res.stdout)
            assertTrue(res.stdout.contains("Repeat anytime with: jnks run list"))

            assertEquals("work", ConfigLoader.readDefaultProfile(configDir))
            val saved = ConfigLoader.readProfileYaml(configDir, "work")
            val job = saved.jobs.getValue("service-a")
            assertEquals("Platform/CI-Service-A", job.path)
            assertEquals("*/service-a", job.repoMatch)
            assertEquals(false, job.triggerable)
        }
    }

    @Test
    @Spec("CONFIG-07", "AUTH-08")
    fun `returning user reuses token_cmd, preserves comments, handles idempotent repeat and conflict cancel`() {
        val configDir = tempDir.resolve("returning")
        val profileFile =
            seedWorkProfile(
                configDir,
                extraYaml =
                    "token_cmd: [\"token-helper\"]\n" +
                        "jobs:\n" +
                        "  deploy:\n" +
                        "    path: Platform/Deploy\n" +
                        "    triggerable: true\n",
                withCredentials = false,
            )
        val mock =
            givenJenkins(baseUrl) {
                requireAuth("jdoe", "dynamic-tok-123")
                job("Platform/CI-Service-A") {
                    child("main") {
                        run(7, result = RunStatus.SUCCESS, duration = 5.seconds, user = "jdoe")
                    }
                }
            }

        // 1. Add service-a without prompting for any API token (password = null!).
        val addRes =
            JnksCommand(
                makeDeps(
                    configDir = configDir,
                    mock = mock,
                    answers = listOf("", "Platform/CI-Service-A", "service-a", "y", "", "y"),
                    password = null,
                ),
            ).test(listOf("init"))
        assertEquals(0, addRes.statusCode, addRes.stderr)
        assertTrue(addRes.stdout.contains("No builds found for branch 'feature/my-change'"))
        assertTrue(addRes.stdout.contains("jnks run list -P work -j service-a --all"))
        val afterAdd = FileIo.readUtf8(profileFile)
        assertTrue(afterAdd.contains("# Keep this comment"))
        assertEquals(true, ConfigLoader.readProfileYaml(configDir, "work").jobs.getValue("deploy").triggerable)
        assertEquals(false, ConfigLoader.readProfileYaml(configDir, "work").jobs.getValue("service-a").triggerable)

        // 2. Repeat setup is idempotent (byte-identical file).
        val repeatRes =
            JnksCommand(
                makeDeps(
                    configDir = configDir,
                    mock = mock,
                    answers = listOf("", "Platform/CI-Service-A", "service-a", "y", ""),
                    password = null,
                ),
            ).test(listOf("init"))
        assertEquals(0, repeatRes.statusCode, repeatRes.stderr)
        assertTrue(repeatRes.stdout.contains("already mapped"))
        assertEquals(afterAdd, FileIo.readUtf8(profileFile))

        // 3. Conflict on existing alias defaults to cancel (leaves file byte-identical).
        val conflictCancelRes =
            JnksCommand(
                makeDeps(
                    configDir = configDir,
                    mock = mock,
                    answers = listOf("", "Platform/CI-Service-A", "deploy", "n", ""),
                    password = null,
                ),
            ).test(listOf("init"))
        assertEquals(0, conflictCancelRes.statusCode, conflictCancelRes.stderr)
        assertTrue(conflictCancelRes.stdout.contains("Setup cancelled; job mappings unchanged."))
        assertEquals(afterAdd, FileIo.readUtf8(profileFile))
    }

    @Test
    @Spec("CONFIG-07")
    fun `cancel after login keeps login, controller mismatch makes zero requests, and non-git works`() {
        // 1. Cancel after completing new login explains that login remains saved.
        val cancelDir = tempDir.resolve("cancel-after-login")
        val cancelMock =
            givenJenkins(baseUrl) {
                requireAuth("jdoe", "secret-tok")
                job("Platform/CI-Service-A") {}
            }
        val cancelRes =
            JnksCommand(
                makeDeps(
                    configDir = cancelDir,
                    mock = cancelMock,
                    answers = listOf("work", baseUrl, "", "Platform/CI-Service-A", "service-a", "n"),
                    runner = gitRunner(remoteUrl = null),
                ),
            ).test(listOf("init"))
        assertEquals(0, cancelRes.statusCode, cancelRes.stderr)
        assertTrue(cancelRes.stdout.contains("Completed login for 'work' remains saved."))
        assertTrue(ConfigLoader.readProfileYaml(cancelDir, "work").jobs.isEmpty())

        // 2. Controller mismatch exits 10 before any job HTTP call.
        val mismatchDir = tempDir.resolve("mismatch")
        seedWorkProfile(mismatchDir)
        val mismatchMock = givenJenkins(baseUrl) {}
        val mismatchExit =
            executeWithExitTrap(
                JnksCommand(
                    makeDeps(
                        configDir = mismatchDir,
                        mock = mismatchMock,
                        answers = listOf("", "https://other.example.com/job/Platform/job/A/"),
                    ),
                ),
                arrayOf("init"),
            )
        assertEquals(ExitCode.USAGE_OR_VALIDATION.code, mismatchExit)
        // Only /whoAmI/api/json from profile reuse check should have been called; zero /job/ requests.
        assertTrue(mismatchMock.recordedRequests.none { it.url.contains("/job/") })

        // 3. Outside git repo allows setup by job alone (repo_match = null).
        val nonGitDir = tempDir.resolve("nongit")
        seedWorkProfile(nonGitDir)
        val nonGitMock =
            givenJenkins(baseUrl) {
                job("Platform/CI-Service-A") {}
            }
        val nonGitRes =
            JnksCommand(
                makeDeps(
                    configDir = nonGitDir,
                    mock = nonGitMock,
                    answers = listOf("", "Platform/CI-Service-A", "service-a", "y"),
                    runner = gitRunner(remoteUrl = null),
                ),
            ).test(listOf("init"))
        assertEquals(0, nonGitRes.statusCode, nonGitRes.stderr)
        assertNull(ConfigLoader.readProfileYaml(nonGitDir, "work").jobs.getValue("service-a").repoMatch)

        // 4. EOF mid-wizard after login reports that completed login remains saved.
        val eofDir = tempDir.resolve("eof-after-login")
        val eofMock = givenJenkins(baseUrl) { requireAuth("jdoe", "secret-tok") }
        val eofExit =
            executeWithExitTrap(
                JnksCommand(
                    makeDeps(
                        configDir = eofDir,
                        mock = eofMock,
                        answers = listOf("work", baseUrl, ""), // EOF at job URL prompt
                        runner = gitRunner(remoteUrl = null),
                    ),
                ),
                arrayOf("init"),
            )
        assertEquals(ExitCode.USAGE_OR_VALIDATION.code, eofExit)
        assertTrue(ConfigLoader.hasProfileFile(eofDir, "work"))
    }
}

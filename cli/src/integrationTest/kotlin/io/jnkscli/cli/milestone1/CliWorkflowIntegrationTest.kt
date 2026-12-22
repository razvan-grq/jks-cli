package io.jnkscli.cli.milestone1

import io.jnkscli.cli.*

import com.github.ajalt.clikt.testing.test
import io.jnkscli.core.config.AliasesOverlayYaml
import io.jnkscli.core.config.ConfigLoader
import io.jnkscli.core.config.JobConfigYaml
import io.jnkscli.core.config.ProfileConfigYaml
import io.jnkscli.core.io.FileIo
import io.jnkscli.core.io.JsonCodec
import io.jnkscli.core.io.YamlCodec
import io.jnkscli.core.model.Credential
import io.jnkscli.core.model.ExitCode
import io.jnkscli.core.model.Origin
import io.jnkscli.core.model.ProcessResult
import io.jnkscli.core.model.ProcessRunner
import io.jnkscli.core.model.RunStatus
import io.jnkscli.core.model.Slugger
import io.jnkscli.core.model.Spec
import io.jnkscli.jenkins.JenkinsClient
import io.jnkscli.jenkins.fixtures.MockJenkinsServer
import io.jnkscli.jenkins.fixtures.givenJenkins
import io.jnkscli.os.FileCredentialStore
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class CliWorkflowIntegrationTest {
    private val nonGitRunner =
        object : ProcessRunner {
            override fun run(
                command: List<String>,
                workingDir: String?,
                timeoutMillis: Long,
            ): ProcessResult = ProcessResult(exitCode = 128, stdout = "", stderr = "not a git repo")
        }

    private fun buildDeps(
        homeDir: Path,
        mock: MockJenkinsServer,
        passwordReader: (String) -> String? = { null },
        lineReader: (String) -> String? = { null },
        nowMillis: () -> Long = { System.currentTimeMillis() },
        sleepMillis: suspend (Long) -> Unit = {},
        minPollIntervalMillis: Long = 5_000L,
        rawOut: ByteArrayOutputStream = ByteArrayOutputStream(),
    ): CliDependencies {
        val configDir = homeDir.resolve(".config/jnks")
        val credsPath = configDir.resolve("credentials.yaml")
        return CliDependencies(
            configDirProvider = { configDir },
            envProvider = { emptyMap() },
            workingDirProvider = { homeDir },
            processRunner = nonGitRunner,
            credentialStoreFactory = { FileCredentialStore(credsPath, homeDir = homeDir) },
            clientFactory = { cfg -> JenkinsClient(cfg, engine = mock.engine) },
            passwordReader = passwordReader,
            lineReader = lineReader,
            sleepMillis = sleepMillis,
            nowMillis = nowMillis,
            minPollIntervalMillis = minPollIntervalMillis,
            rawOut = rawOut,
        )
    }

    private fun seedWorkProfile(
        homeDir: Path,
        baseUrl: String = "https://jenkins.example.com",
        token: String = "tok-123",
    ) {
        val configDir = homeDir.resolve(".config/jnks")
        ConfigLoader.saveProfile(
            configDir,
            "work",
            ProfileConfigYaml(
                url = baseUrl,
                user = "jdoe",
                jobs =
                    mapOf(
                        "service-a" to JobConfigYaml(path = "Platform/CI-Service-A", repoMatch = "*/service-a"),
                        "service-a-e2e" to JobConfigYaml(path = "Platform/Test/Service-A-E2E", triggerable = false),
                    ),
            ),
        )
        ConfigLoader.setDefaultProfile(configDir, "work")
        val store = FileCredentialStore(configDir.resolve("credentials.yaml"), homeDir = homeDir)
        store.save("work", Credential(Origin.parse(baseUrl), token))
    }

    @Test
    @Spec("AUTH-05", "AUTH-06", "CONFIG-01", "CONFIG-05", "CLI-02", "CLI-03", "CLI-04")
    fun `auth login status logout, profile list use, and completion work end-to-end`(
        @TempDir homeDir: Path,
    ) {
        val mock =
            givenJenkins("https://jenkins.example.com") {
                whoAmI("jdoe", authenticated = true)
                requireAuth("jdoe", "my-api-token")
            }

        val inputs = ArrayDeque(listOf("work", "https://jenkins.example.com", "jdoe"))
        val deps =
            buildDeps(
                homeDir = homeDir,
                mock = mock,
                lineReader = { inputs.removeFirstOrNull() },
                passwordReader = { "my-api-token" },
            )

        // 1. auth login creates profile, prints /me/security/, verifies token, saves 0600 credentials
        val loginRes = JnksCommand(deps).test(listOf("auth", "login", "--json"))
        assertEquals(0, loginRes.statusCode)
        assertTrue(loginRes.stderr.contains("https://jenkins.example.com/me/security/"))
        assertFalse(loginRes.stderr.contains("/me/configure"))
        val loginJson = JsonCodec.decode(AuthStatusJson.serializer(), loginRes.stdout)
        assertEquals(1, loginJson.schemaVersion)
        assertEquals("work", loginJson.profile)
        assertEquals("jdoe", loginJson.resolvedUser)
        assertTrue(loginJson.authenticated)

        // 2. auth status verifies read-only check
        val statusRes = JnksCommand(deps).test(listOf("auth", "status", "-P", "work", "--json"))
        assertEquals(0, statusRes.statusCode)
        val statusJson = JsonCodec.decode(AuthStatusJson.serializer(), statusRes.stdout)
        assertEquals("jdoe", statusJson.resolvedUser)

        // 3. profile list & profile use
        ConfigLoader.saveProfile(
            homeDir.resolve(".config/jnks"),
            "personal",
            ProfileConfigYaml(url = "https://ci.personal.example.com", user = "jane"),
        )
        val listRes = JnksCommand(deps).test(listOf("profile", "list", "--json"))
        assertEquals(0, listRes.statusCode)
        val listJson = JsonCodec.decode(ProfileListJson.serializer(), listRes.stdout)
        assertEquals("work", listJson.defaultProfile)
        assertEquals(listOf("personal", "work"), listJson.profiles.map { it.name })

        val useRes = JnksCommand(deps).test(listOf("profile", "use", "personal", "--json"))
        assertEquals(0, useRes.statusCode)
        assertEquals("personal", ConfigLoader.load(homeDir.resolve(".config/jnks")).defaultProfile)

        // 4. auth logout removes token -> subsequent auth status exits 11
        val logoutRes = JnksCommand(deps).test(listOf("auth", "logout", "-P", "work", "--json"))
        assertEquals(0, logoutRes.statusCode)
        assertTrue(JsonCodec.decode(AuthLogoutJson.serializer(), logoutRes.stdout).removed)

        val unauthExit = executeWithExitTrap(JnksCommand(deps), arrayOf("auth", "status", "-P", "work"))
        assertEquals(ExitCode.AUTH_FAILED.code, unauthExit)

        // 5. completion zsh | bash | fish | powershell
        for (shell in listOf("zsh", "bash", "fish", "powershell")) {
            val compRes = JnksCommand(deps).test(listOf("completion", shell))
            assertEquals(0, compRes.statusCode, "completion $shell failed: ${compRes.stderr}")
            assertTrue(compRes.stdout.isNotBlank())
        }
    }

    @Test
    @Spec("API-01", "API-02", "IO-01")
    fun `api command enforces allowlist and returns raw JSON`(
        @TempDir homeDir: Path,
    ) {
        val mock =
            givenJenkins("https://jenkins.example.com") {
                whoAmI("jdoe")
                rawEndpoint("/job/Platform/job/CI-Service-A/job/feature%252Fx/1/api/json", """{"number":1}""")
            }
        seedWorkProfile(homeDir)
        val rawOut = ByteArrayOutputStream()
        val deps = buildDeps(homeDir, mock, rawOut = rawOut)

        val okRes = JnksCommand(deps).test(listOf("api", "/whoAmI/api/json", "--query", "tree=name"))
        assertEquals(0, okRes.statusCode)
        assertTrue(rawOut.toString(StandardCharsets.UTF_8).contains("\"jdoe\""))

        // Disallowed build trigger -> exit 10
        assertEquals(
            ExitCode.USAGE_OR_VALIDATION.code,
            executeWithExitTrap(JnksCommand(deps), arrayOf("api", "/job/Platform/job/CI-Service-A/build")),
        )
        // Unconfigured job path -> exit 10
        assertEquals(
            ExitCode.USAGE_OR_VALIDATION.code,
            executeWithExitTrap(JnksCommand(deps), arrayOf("api", "/job/Other/job/Secret/api/json")),
        )

        // API-02: a multibranch child of a configured job (`feature/x` -> `feature%252Fx`, NAMING-02) is allowed in scoped mode
        rawOut.reset()
        val childRes = JnksCommand(deps).test(listOf("api", "/job/Platform/job/CI-Service-A/job/feature%252Fx/1/api/json"))
        assertEquals(0, childRes.statusCode, childRes.stderr)
        assertEquals("""{"number":1}""", rawOut.toString(StandardCharsets.UTF_8))

        // API-01: encoded separators and double-encoded traversal -> exit 10
        for (bad in listOf(
            "/job/Platform/job/CI-Service-A/14/artifact/..%2F..%2Fbuild",
            "/job/Platform/job/CI-Service-A/job/a%2Fb/1/api/json",
            "/job/Platform/job/CI-Service-A/job/%252E%252E/1/api/json",
            "/job/Platform/job/CI-Service-A/job/x%252F..%252Fbuild/1/api/json",
        )) {
            assertEquals(
                ExitCode.USAGE_OR_VALIDATION.code,
                executeWithExitTrap(JnksCommand(deps), arrayOf("api", bad)),
                "Expected exit 10 for '$bad'",
            )
        }
    }

    @Test
    @Spec("NAMING-01", "COMMANDS-01", "COMMANDS-03", "COMMANDS-04", "COMMANDS-05", "COMMANDS-08", "IO-01", "IO-02", "IO-04", "CLI-02")
    fun `run list, view, log, params, artifacts, download, and save work end-to-end`(
        @TempDir homeDir: Path,
    ) {
        val mock =
            givenJenkins("https://jenkins.example.com") {
                job("Platform/CI-Service-A") {
                    child("feature/my-branch") {
                        param("TEST_FILTER", choices = listOf("ALL", "SMOKE"), default = "ALL")
                        param("RUN_E2E", default = "true")
                        param("DEPLOY_SECRET", isPassword = true)
                        run(14, result = RunStatus.SUCCESS, user = "jdoe") {
                            paramValue("TEST_FILTER", "SMOKE")
                            paramValue("RUN_E2E", "true")
                            paramValue("DEPLOY_SECRET", "top-secret", isPassword = true)
                            stage("Build", duration = 2.minutes, wait = 45.seconds)
                            testReport(passCount = 5, failCount = 0, skipCount = 1, suiteName = "unit")
                            artifact("reports/output.xml", "<report>ok</report>")
                            artifact("logs/app.log", "line1\nline2\n")
                            downstream("Platform/Test/Service-A-E2E", number = 3899, result = RunStatus.FAILURE) {
                                consoleText("e2e line 1\ne2e failure\n")
                                artifact("e2e.txt", "boom")
                            }
                        }
                    }
                }
                queueItem(id = 7L, jobPath = "Platform/CI-Service-A", child = "feature/my-branch", user = "jdoe")
            }

        seedWorkProfile(homeDir)
        val deps = buildDeps(homeDir, mock)

        // 1. run list --mine --json includes queued #q7, parent #14 (with downstream ref), and downstream #3899
        val listRes = JnksCommand(deps).test(listOf("run", "list", "--mine", "--json"))
        assertEquals(0, listRes.statusCode)
        val listJson = JsonCodec.decode(RunListJson.serializer(), listRes.stdout)
        assertEquals(1, listJson.schemaVersion)
        assertEquals("work", listJson.profile)
        val ids = listJson.runs.map { it.runId }
        assertTrue("service-a:feature/my-branch#q7" in ids)
        assertTrue("service-a:feature/my-branch#14" in ids)
        assertTrue("service-a-e2e#3899" in ids)

        // 2. run view on numbered run & queued run
        val viewRes = JnksCommand(deps).test(listOf("run", "view", "service-a:feature/my-branch#14", "--json"))
        assertEquals(0, viewRes.statusCode)
        val viewJson = JsonCodec.decode(RunViewJson.serializer(), viewRes.stdout)
        assertEquals(RunStatus.SUCCESS, viewJson.status)
        assertEquals(45_000L, viewJson.totalNodeWaitMillis)
        assertEquals(45_000L, viewJson.stages.single().nodeWaitMillis)
        assertEquals(5, viewJson.testReport?.passCount)
        assertEquals(listOf("service-a-e2e#3899"), viewJson.downstream.map { it.runId })

        val qViewRes = JnksCommand(deps).test(listOf("run", "view", "service-a:feature/my-branch#q7", "--json"))
        assertEquals(0, qViewRes.statusCode)
        val qViewJson = JsonCodec.decode(RunViewJson.serializer(), qViewRes.stdout)
        assertEquals(RunStatus.QUEUED, qViewJson.status)
        assertNotNull(qViewJson.queueItem)

        // 3. run log (--tail, --downstream, -o)
        val logOut = homeDir.resolve("combined.log")
        val logRes =
            JnksCommand(deps).test(
                listOf("run", "log", "service-a:feature/my-branch#14", "--tail", "2", "--downstream", "-o", logOut.toString()),
            )
        assertEquals(0, logRes.statusCode)
        val savedLog = FileIo.readUtf8(logOut)
        assertTrue(savedLog.contains("=== Downstream: service-a-e2e#3899 ==="))
        assertTrue(savedLog.contains("e2e failure"))

        // 4. run params (--diff, --yaml, password omitted + stderr warning)
        val paramsDiffRes = JnksCommand(deps).test(listOf("run", "params", "service-a:feature/my-branch#14", "--diff", "--json"))
        assertEquals(0, paramsDiffRes.statusCode)
        assertTrue(paramsDiffRes.stderr.contains("review string parameters"))
        val paramsJson = JsonCodec.decode(RunParamsJson.serializer(), paramsDiffRes.stdout)
        assertEquals(mapOf("TEST_FILTER" to "SMOKE"), paramsJson.parameters)
        assertEquals(listOf("DEPLOY_SECRET"), paramsJson.omittedPasswords)
        assertNull(paramsJson.parameters["DEPLOY_SECRET"])

        val paramsYamlRes = JnksCommand(deps).test(listOf("run", "params", "service-a:feature/my-branch#14", "--diff", "--yaml"))
        assertEquals(0, paramsYamlRes.statusCode)
        val parsedOverlay = YamlCodec.decode(AliasesOverlayYaml.serializer(), paramsYamlRes.stdout)
        assertEquals(mapOf("TEST_FILTER" to "SMOKE"), parsedOverlay.aliases["from-run"])
        assertFalse(paramsYamlRes.stdout.contains("DEPLOY_SECRET"))

        // 5. run artifacts & run download --pattern
        val artRes = JnksCommand(deps).test(listOf("run", "artifacts", "service-a:feature/my-branch#14", "--json"))
        assertEquals(0, artRes.statusCode)
        assertEquals(2, JsonCodec.decode(RunArtifactsJson.serializer(), artRes.stdout).artifacts.size)

        val dlDir = homeDir.resolve("downloads")
        val dlRes =
            JnksCommand(deps).test(
                listOf(
                    "run",
                    "download",
                    "service-a:feature/my-branch#14",
                    "--pattern",
                    "*.xml",
                    "-o",
                    dlDir.toString(),
                    "--json",
                ),
            )
        assertEquals(0, dlRes.statusCode)
        val dlJson = JsonCodec.decode(RunDownloadJson.serializer(), dlRes.stdout)
        assertEquals(1, dlJson.files.size)
        assertEquals("<report>ok</report>", FileIo.readUtf8(dlDir.resolve("reports/output.xml")))

        // 6. run save archives parent + downstream into Section 9 layout
        val saveDir = homeDir.resolve("saved-run-14")
        val saveRes = JnksCommand(deps).test(listOf("run", "save", "service-a:feature/my-branch#14", saveDir.toString(), "--json"))
        assertEquals(0, saveRes.statusCode)
        val saveJson = JsonCodec.decode(RunSaveJson.serializer(), saveRes.stdout)
        assertEquals(2, saveJson.artifactCount)
        assertEquals(1, saveJson.downstreamDirectories.size)
        assertTrue(Files.isRegularFile(saveDir.resolve("metadata.json")))
        val dsDirName = Slugger.runDirectoryName("service-a-e2e", null, 3899)
        assertTrue(Files.isRegularFile(saveDir.resolve("downstream/$dsDirName/metadata.json")))
    }

    @Test
    @Spec("COMMANDS-06", "CLI-01", "API-03", "IO-04")
    fun `run watch enforces exit codes 0, 1, 2, 5, 6, 7, 10 and saves on completion`(
        @TempDir homeDir: Path,
    ) {
        val mock =
            givenJenkins("https://jenkins.example.com") {
                job("Platform/CI-Service-A") {
                    run(1, result = RunStatus.SUCCESS, user = "jdoe") {
                        artifact("out.txt", "ok")
                    }
                    run(2, result = RunStatus.FAILURE, user = "jdoe")
                    run(3, result = RunStatus.UNSTABLE, user = "jdoe")
                    run(4, result = RunStatus.RUNNING, building = true, user = "other-user")
                }
                queueItem(id = 11L, jobPath = "Platform/CI-Service-A", cancelled = true, user = "jdoe")
            }

        seedWorkProfile(homeDir)
        val clock = AtomicLong(1_000L)
        val deps =
            buildDeps(
                homeDir = homeDir,
                mock = mock,
                nowMillis = { clock.get() },
                sleepMillis = { ms -> clock.addAndGet(ms) },
            )

        // Exit 0 + --save
        val watchSaveDir = homeDir.resolve("watched-save")
        assertEquals(
            ExitCode.SUCCESS.code,
            executeWithExitTrap(JnksCommand(deps), arrayOf("run", "watch", "service-a#1", "--save", watchSaveDir.toString())),
        )
        assertTrue(Files.isRegularFile(watchSaveDir.resolve("metadata.json")))

        // Exit 1 (FAILURE), Exit 2 (UNSTABLE), Exit 5 (QUEUE_CANCELLED)
        assertEquals(ExitCode.BUILD_FAILURE.code, executeWithExitTrap(JnksCommand(deps), arrayOf("run", "watch", "service-a#2")))
        assertEquals(ExitCode.BUILD_UNSTABLE.code, executeWithExitTrap(JnksCommand(deps), arrayOf("run", "watch", "service-a#3")))
        assertEquals(ExitCode.QUEUE_CANCELLED.code, executeWithExitTrap(JnksCommand(deps), arrayOf("run", "watch", "service-a#q11")))

        // Exit 7 (WATCH_TIMEOUT on still-running build #4)
        assertEquals(
            ExitCode.WATCH_TIMEOUT.code,
            executeWithExitTrap(JnksCommand(deps), arrayOf("run", "watch", "service-a#4", "--interval", "5s", "--timeout", "10s")),
        )

        // Exit 6 (NOTHING_TO_WATCH when `--mine` has zero active builds; #4 belongs to other-user)
        assertEquals(
            ExitCode.NOTHING_TO_WATCH.code,
            executeWithExitTrap(JnksCommand(deps), arrayOf("run", "watch")),
        )

        // Exit 10 (S6 minimum poll interval floor)
        assertEquals(
            ExitCode.USAGE_OR_VALIDATION.code,
            executeWithExitTrap(JnksCommand(deps), arrayOf("run", "watch", "service-a#1", "--interval", "1s")),
        )
    }

    @Test
    @Spec("COMMANDS-01", "COMMANDS-06", "COMMANDS-08", "AUTH-06")
    fun `multi-run watch polls concurrently, run list deduplicates, orphan logout works, and params rejects json+yaml`(
        @TempDir homeDir: Path,
    ) {
        val mock =
            givenJenkins("https://jenkins.example.com") {
                job("Platform/CI-Service-A") {
                    child("feature/my-branch") {
                        run(14, result = RunStatus.SUCCESS, user = "jdoe") {
                            downstream("Platform/Test/Service-A-E2E", number = 3899, result = RunStatus.SUCCESS)
                        }
                    }
                    // Slow active run owned by jdoe
                    run(20, result = RunStatus.RUNNING, building = true, user = "jdoe")
                }
                // Active queued item owned by jdoe (assigned to already-failed build #21)
                queueItem(id = 12L, jobPath = "Platform/CI-Service-A", user = "jdoe")
            }

        seedWorkProfile(homeDir)
        val clock = AtomicLong(1_000L)
        val deps =
            buildDeps(
                homeDir = homeDir,
                mock = mock,
                nowMillis = { clock.get() },
                sleepMillis = { ms -> clock.addAndGet(ms) },
            )

        // 1. Default job+branch `run list` must NOT duplicate runs when linking downstream
        val listRes = JnksCommand(deps).test(listOf("run", "list", "-j", "service-a", "-b", "feature/my-branch", "--json"))
        assertEquals(0, listRes.statusCode)
        val listJson = JsonCodec.decode(RunListJson.serializer(), listRes.stdout)
        assertEquals(listOf("service-a:feature/my-branch#14"), listJson.runs.map { it.runId })
        assertEquals(listOf("service-a-e2e#3899"), listJson.runs.single().downstream.map { it.runId })

        // 2. Multi-run `run watch` polls both #20 and #q12 in a shared loop and exits 7 on timeout
        val watchRes = JnksCommand(deps).test(listOf("run", "watch", "--interval", "5s", "--timeout", "10s", "--json"))
        assertEquals(ExitCode.WATCH_TIMEOUT.code, watchRes.statusCode)
        val watchJson = JsonCodec.decode(RunWatchJson.serializer(), watchRes.stdout)
        assertEquals(2, watchJson.results.size)
        assertEquals(setOf("service-a#20", "service-a#q12"), watchJson.results.map { it.runId }.toSet())

        // 3. `run params --json --yaml` fails with exit 10
        assertEquals(
            ExitCode.USAGE_OR_VALIDATION.code,
            executeWithExitTrap(JnksCommand(deps), arrayOf("run", "params", "service-a:feature/my-branch#14", "--json", "--yaml")),
        )

        // 4. `auth logout -P deleted` cleans up orphaned token even without `profiles/deleted.yaml`
        val store = FileCredentialStore(homeDir.resolve(".config/jnks/credentials.yaml"), homeDir = homeDir)
        store.save("deleted", Credential(Origin.parse("https://old.example.com"), "old-tok"))
        val logoutRes = JnksCommand(deps).test(listOf("auth", "logout", "-P", "deleted", "--json"))
        assertEquals(0, logoutRes.statusCode)
        assertTrue(JsonCodec.decode(AuthLogoutJson.serializer(), logoutRes.stdout).removed)
    }
}

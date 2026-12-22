package io.jnkscli.cli.status

import com.github.ajalt.clikt.testing.test
import io.jnkscli.cli.CliDependencies
import io.jnkscli.cli.JnksCommand
import io.jnkscli.cli.StatusSnapshotJson
import io.jnkscli.cli.executeWithExitTrap
import io.jnkscli.core.io.JsonCodec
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
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class StatusCommandIntegrationTest {
    private val baseUrl = "https://jenkins.example.com"
    private val fixedNow = Instant.parse("2026-12-21T12:00:00Z")

    @TempDir
    lateinit var tempDir: Path

    private val noGitRunner =
        object : ProcessRunner {
            override fun run(
                command: List<String>,
                workingDir: String?,
                timeoutMillis: Long,
            ): ProcessResult = ProcessResult(128, "", "not a git repo")
        }

    private fun makeDeps(
        configDir: Path,
        mock: MockJenkinsServer,
        env: Map<String, String> = emptyMap(),
        isStdoutTty: Boolean = false,
        terminalWidth: Int? = null,
        sleepHook: (Long) -> Unit = {},
    ): CliDependencies =
        CliDependencies(
            configDirProvider = { configDir },
            envProvider = { env },
            workingDirProvider = { tempDir },
            processRunner = noGitRunner,
            credentialStoreFactory = { dir -> FileCredentialStore(dir.resolve("credentials.yaml"), homeDir = tempDir) },
            clientFactory = { cfg -> JenkinsClient(cfg, engine = mock.engine) },
            sleepMillis = sleepHook,
            nowMillis = { fixedNow.toEpochMilli() },
            minPollIntervalMillis = 1_000L,
            isStdoutTty = { isStdoutTty },
            terminalWidth = { terminalWidth },
        )

    private fun seedProfile(
        configDir: Path,
        jobsYaml: String =
            """
            jobs:
              service-a:
                path: Platform/CI-Service-A
              service-b:
                path: Platform/CI-Service-B
            """.trimIndent() + "\n",
    ) {
        val profilesDir = Files.createDirectories(configDir.resolve("profiles"))
        Files.writeString(configDir.resolve("config.yaml"), "default_profile: work\n")
        Files.writeString(
            profilesDir.resolve("work.yaml"),
            "url: $baseUrl\nuser: jdoe\n$jobsYaml",
        )
        val creds = configDir.resolve("credentials.yaml")
        Files.writeString(creds, "profiles:\n  work:\n    origin: $baseUrl\n    token: tok-123\n")
        runCatching { Files.setPosixFilePermissions(creds, PosixFilePermissions.fromString("rw-------")) }
    }

    @Test
    @Spec("COMMANDS-11", "CLI-02", "CLI-07")
    fun `status renders active runs, wfapi stage, graceful 404 stage, and recent failures in both editions`() {
        val configDir = tempDir.resolve("cfg-both")
        seedProfile(configDir)
        val mock =
            givenJenkins(baseUrl) {
                job("Platform/CI-Service-A") {
                    child("PR-42") {
                        changeRequest(
                            id = "42",
                            title = "Very long pull request title for narrow terminal truncation check",
                        )
                        run(
                            10,
                            result = RunStatus.RUNNING,
                            duration = 30.seconds,
                            timestampMillis = fixedNow.minusSeconds(95).toEpochMilli(),
                            user = "jdoe",
                        ) {
                            stage("Build", duration = 20.seconds, status = "SUCCESS")
                            stage("Test", duration = 10.seconds, status = "IN_PROGRESS")
                        }
                        run(
                            9,
                            result = RunStatus.FAILURE,
                            duration = 2.minutes,
                            timestampMillis = fixedNow.minusSeconds(600).toEpochMilli(),
                            user = "jdoe",
                        )
                    }
                }
                job("Platform/CI-Service-B") {
                    run(
                        5,
                        result = RunStatus.RUNNING,
                        duration = 15.seconds,
                        timestampMillis = fixedNow.minusSeconds(15).toEpochMilli(),
                        user = "jdoe",
                    ) {
                        disableWfApi()
                    }
                    run(
                        4,
                        result = RunStatus.UNSTABLE,
                        duration = 40.seconds,
                        timestampMillis = fixedNow.minusSeconds(300).toEpochMilli(),
                        user = "jdoe",
                    )
                    run(
                        3,
                        result = RunStatus.SUCCESS,
                        duration = 1.minutes,
                        timestampMillis = fixedNow.minusSeconds(900).toEpochMilli(),
                        user = "jdoe",
                    )
                }
                queueItem(id = 77L, jobPath = "Platform/CI-Service-B", user = "jdoe")
            }

        for (readOnly in listOf(false, true)) {
            val jsonRes = JnksCommand(makeDeps(configDir, mock), readOnly = readOnly).test(listOf("--json", "status"))
            assertEquals(0, jsonRes.statusCode, "readOnly=$readOnly stderr=${jsonRes.stderr}")
            val snap = JsonCodec.decode(StatusSnapshotJson.serializer(), jsonRes.stdout)
            assertEquals("work", snap.profile)
            assertEquals(baseUrl, snap.url)
            assertFalse(snap.stale)
            assertNull(snap.error)
            assertEquals(3, snap.active.size)
            val prRun = snap.active.first { it.runId == "service-a:PR-42#10" }
            assertEquals("Test", prRun.stage)
            assertEquals(95_000L, prRun.elapsedMillis)
            val noWfRun = snap.active.first { it.runId == "service-b#5" }
            assertNull(noWfRun.stage)
            assertTrue(snap.active.any { it.runId == "service-b#q77" && it.status == RunStatus.QUEUED })
            assertEquals(listOf("service-b#4", "service-a:PR-42#9"), snap.recentFailures.map { it.runId })
        }

        // Piped plain output has zero ANSI escape sequences
        val plainRes = JnksCommand(makeDeps(configDir, mock, isStdoutTty = false)).test(listOf("status"))
        assertEquals(0, plainRes.statusCode, plainRes.stderr)
        assertFalse('\u001b' in plainRes.stdout)
        assertTrue(plainRes.stdout.contains("Profile: work ($baseUrl)"))
        assertTrue(plainRes.stdout.contains("Active (3):"))
        assertTrue(plainRes.stdout.contains("Recent failures (2):"))
        assertTrue(plainRes.stdout.contains("Test"))

        // Narrow terminal truncates TITLE with ASCII ellipsis while preserving full RUN ID
        val narrowRes =
            JnksCommand(makeDeps(configDir, mock, isStdoutTty = true, terminalWidth = 65)).test(listOf("--no-color", "status"))
        assertEquals(0, narrowRes.statusCode, narrowRes.stderr)
        assertTrue(narrowRes.stdout.contains("service-a:PR-42#10"))
        assertTrue(narrowRes.stdout.contains("..."))

        // Quiet output emits compact run/status lines
        val quietRes = JnksCommand(makeDeps(configDir, mock)).test(listOf("-q", "status"))
        assertEquals(0, quietRes.statusCode, quietRes.stderr)
        assertTrue(quietRes.stdout.contains("service-a:PR-42#10 running"))
        assertTrue(quietRes.stdout.contains("service-b#4 unstable"))
    }

    @Test
    @Spec("COMMANDS-11", "API-03", "CLI-01", "CLI-06")
    fun `status handles empty jobs hint, stale watch refresh, auth exit, NDJSON, interruption, and validation errors`() {
        // 1. Empty jobs hint makes zero Jenkins requests
        val emptyDir = tempDir.resolve("cfg-empty")
        seedProfile(emptyDir, jobsYaml = "jobs: {}\n")
        val emptyMock = givenJenkins(baseUrl) {}
        val emptyRes = JnksCommand(makeDeps(emptyDir, emptyMock)).test(listOf("status"))
        assertEquals(0, emptyRes.statusCode, emptyRes.stderr)
        assertTrue(emptyRes.stdout.contains("jnks init"))
        assertTrue(emptyMock.recordedRequests.isEmpty())

        // 2. --watch preserves last snapshot visibly marked STALE on transient 500, emits NDJSON under --json
        val watchDir = tempDir.resolve("cfg-watch")
        seedProfile(watchDir, jobsYaml = "jobs:\n  service-a:\n    path: Platform/CI-Service-A\n")
        val callCount = AtomicInteger(0)
        val okTree =
            """{"_class":"hudson.model.FreeStyleProject","name":"CI-Service-A","fullName":"Platform/CI-Service-A","url":"$baseUrl/job/Platform/job/CI-Service-A/","builds":[{"number":12,"building":false,"result":"FAILURE","timestamp":${fixedNow.minusSeconds(120).toEpochMilli()},"duration":30000,"url":"$baseUrl/job/Platform/job/CI-Service-A/12/","actions":[]}]}"""
        val watchMock =
            givenJenkins(baseUrl) {
                dynamicEndpoint("/job/Platform/job/CI-Service-A/api/json") {
                    if (callCount.incrementAndGet() == 1) 200 to okTree else 500 to "boom"
                }
            }
        val sleeps = AtomicInteger(0)
        val watchCmd =
            JnksCommand(
                makeDeps(
                    watchDir,
                    watchMock,
                    sleepHook = {
                        if (sleeps.incrementAndGet() >= 2) throw InterruptedException("stop")
                    },
                ),
            )
        val watchExit = executeWithExitTrap(watchCmd, arrayOf("status", "--watch", "--interval", "2s"))
        assertEquals(130, watchExit)
        assertTrue(Thread.interrupted())
        assertEquals(2, callCount.get())

        // Verify NDJSON (one decodable JSON object per line) stale snapshot explicitly
        val jsonSleeps = AtomicInteger(0)
        callCount.set(0)
        val watchJsonRes =
            JnksCommand(
                makeDeps(
                    watchDir,
                    watchMock,
                    sleepHook = {
                        if (jsonSleeps.incrementAndGet() >= 2) throw InterruptedException("stop")
                    },
                ),
            ).test(listOf("--json", "status", "--watch", "--interval", "2s"))
        assertEquals(130, watchJsonRes.statusCode)
        assertTrue(Thread.interrupted())
        val lines = watchJsonRes.stdout.lineSequence().filter(String::isNotBlank).toList()
        assertEquals(2, lines.size, watchJsonRes.stdout)
        val firstSnap = JsonCodec.decode(StatusSnapshotJson.serializer(), lines[0])
        val secondSnap = JsonCodec.decode(StatusSnapshotJson.serializer(), lines[1])
        assertFalse(firstSnap.stale)
        assertTrue(secondSnap.stale)
        assertEquals("service-a#12", secondSnap.recentFailures.single().runId)

        // 3. Mid-watch HTTP 401 stops immediately with exit 11 instead of looping STALE
        val midAuthCount = AtomicInteger(0)
        val midAuthMock =
            givenJenkins(baseUrl) {
                dynamicEndpoint("/job/Platform/job/CI-Service-A/api/json") {
                    if (midAuthCount.incrementAndGet() == 1) 200 to okTree else 401 to "expired"
                }
            }
        val midAuthExit = executeWithExitTrap(JnksCommand(makeDeps(watchDir, midAuthMock)), arrayOf("status", "--watch", "--interval", "2s"))
        assertEquals(ExitCode.AUTH_FAILED.code, midAuthExit)
        assertEquals(2, midAuthCount.get())

        // 4. Quiet mode still prints STALE when active + recent_failures are empty
        val emptyOkTree =
            """{"_class":"hudson.model.FreeStyleProject","name":"CI-Service-A","fullName":"Platform/CI-Service-A","url":"$baseUrl/job/Platform/job/CI-Service-A/","builds":[]}"""
        val quietCount = AtomicInteger(0)
        val quietStaleMock =
            givenJenkins(baseUrl) {
                dynamicEndpoint("/job/Platform/job/CI-Service-A/api/json") {
                    if (quietCount.incrementAndGet() == 1) 200 to emptyOkTree else 500 to "boom"
                }
            }
        val quietSleeps = AtomicInteger(0)
        val quietRes =
            JnksCommand(
                makeDeps(
                    watchDir,
                    quietStaleMock,
                    sleepHook = {
                        if (quietSleeps.incrementAndGet() >= 2) throw InterruptedException("stop")
                    },
                ),
            ).test(listOf("-q", "status", "--watch", "--interval", "2s"))
        assertEquals(130, quietRes.statusCode)
        assertTrue(Thread.interrupted())
        assertTrue(quietRes.stdout.contains("STALE"))

        // 5. Initial HTTP 401 fails with exit 11
        val authMock = givenJenkins(baseUrl) { requireAuth("jdoe", "different-token") }
        val authExit = executeWithExitTrap(JnksCommand(makeDeps(watchDir, authMock)), arrayOf("status"))
        assertEquals(ExitCode.AUTH_FAILED.code, authExit)

        // 6. Invalid interval / limit fail with exit 10
        val badInterval = executeWithExitTrap(JnksCommand(makeDeps(watchDir, authMock)), arrayOf("status", "--interval", "200ms"))
        assertEquals(ExitCode.USAGE_OR_VALIDATION.code, badInterval)
        val badLimit = executeWithExitTrap(JnksCommand(makeDeps(watchDir, authMock)), arrayOf("status", "--limit", "0"))
        assertEquals(ExitCode.USAGE_OR_VALIDATION.code, badLimit)
    }

    private val jobAApi = "/job/Platform/job/CI-Service-A/api/json"
    private val jobBApi = "/job/Platform/job/CI-Service-B/api/json"

    private fun failedBuildOfServiceA() =
        """{"_class":"hudson.model.FreeStyleProject","name":"CI-Service-A","fullName":"Platform/CI-Service-A","builds":[{"number":12,"building":false,"result":"FAILURE","timestamp":${fixedNow.minusSeconds(120).toEpochMilli()},"duration":30000,"actions":[]}]}"""

    @Test
    @Spec("COMMANDS-11", "COMMANDS-07", "CLI-02")
    fun `status shows the readable jobs and warns about an unreadable one with exit 0`() {
        val configDir = tempDir.resolve("cfg-partial")
        seedProfile(configDir)
        for (status in listOf(403, 500)) {
            val mock =
                givenJenkins(baseUrl) {
                    rawEndpoint(jobAApi, failedBuildOfServiceA())
                    rawEndpoint(jobBApi, "no", status = status)
                }

            val res = JnksCommand(makeDeps(configDir, mock)).test(listOf("--json", "status"))

            assertEquals(0, res.statusCode, res.stderr)
            val snapshot = JsonCodec.decode(StatusSnapshotJson.serializer(), res.stdout)
            assertEquals(listOf("service-a#12"), snapshot.recentFailures.map { it.runId })
            val warning = snapshot.warnings.single()
            assertTrue("skipped configured job 'service-b'; results may be incomplete" in warning && "$status" in warning, warning)
            assertTrue(warning in res.stderr, res.stderr)
        }
    }

    @Test
    @Spec("COMMANDS-11", "COMMANDS-07", "CLI-01")
    fun `status still fails on rejected credentials or when no job is readable`() {
        val configDir = tempDir.resolve("cfg-unreadable")
        seedProfile(configDir)
        val cases =
            listOf(
                Triple(200, 401, ExitCode.AUTH_FAILED),
                Triple(403, 403, ExitCode.FORBIDDEN),
                Triple(403, 503, ExitCode.RUNTIME_ERROR),
                Triple(404, 403, ExitCode.FORBIDDEN),
            )
        for ((statusA, statusB, expected) in cases) {
            val mock =
                givenJenkins(baseUrl) {
                    rawEndpoint(jobAApi, failedBuildOfServiceA(), status = statusA)
                    rawEndpoint(jobBApi, "no", status = statusB)
                }
            assertEquals(
                expected.code,
                executeWithExitTrap(JnksCommand(makeDeps(configDir, mock)), arrayOf("status")),
                "$statusA and $statusB",
            )
        }
    }

    @Test
    @Spec("COMMANDS-11", "COMMANDS-07")
    fun `an unreadable stage leaves the dashboard intact but fails a single requested job`() {
        val configDir = tempDir.resolve("cfg-stage")
        seedProfile(configDir)
        val mock =
            givenJenkins(baseUrl) {
                rawEndpoint(jobAApi, failedBuildOfServiceA())
                job("Platform/CI-Service-B") { run(5, result = RunStatus.RUNNING) { stage("Build", status = "IN_PROGRESS") } }
                rawEndpoint("/job/Platform/job/CI-Service-B/5/wfapi/describe", "no", status = 403)
            }

        val res = JnksCommand(makeDeps(configDir, mock)).test(listOf("--json", "status"))

        assertEquals(0, res.statusCode, res.stderr)
        val snapshot = JsonCodec.decode(StatusSnapshotJson.serializer(), res.stdout)
        assertEquals("service-b#5", snapshot.active.single().runId)
        assertNull(snapshot.active.single().stage)
        assertEquals(1, snapshot.recentFailures.size)
        assertTrue("current stage of 'service-b#5' unavailable" in snapshot.warnings.single(), res.stdout)
        val single = executeWithExitTrap(JnksCommand(makeDeps(configDir, mock)), arrayOf("status", "-j", "service-b"))
        assertEquals(ExitCode.FORBIDDEN.code, single)
    }
}

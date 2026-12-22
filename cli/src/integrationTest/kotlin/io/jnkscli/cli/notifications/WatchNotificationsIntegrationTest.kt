package io.jnkscli.cli.notifications

import com.github.ajalt.clikt.testing.test
import io.jnkscli.cli.CliDependencies
import io.jnkscli.cli.JnksCommand
import io.jnkscli.cli.RunWatchJson
import io.jnkscli.cli.executeWithExitTrap
import io.jnkscli.core.io.JsonCodec
import io.jnkscli.core.model.DesktopNotification
import io.jnkscli.core.model.DesktopNotifier
import io.jnkscli.core.model.ExitCode
import io.jnkscli.core.model.JenkinsPathEncoder
import io.jnkscli.core.model.NotificationDeliveryResult
import io.jnkscli.core.model.RunStatus
import io.jnkscli.core.model.Spec
import io.jnkscli.jenkins.JenkinsClient
import io.jnkscli.jenkins.fixtures.MockJenkinsServer
import io.jnkscli.jenkins.fixtures.givenJenkins
import io.jnkscli.os.FileCredentialStore
import io.jnkscli.os.JvmProcessRunner
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class WatchNotificationsIntegrationTest {
    private val baseUrl = "https://jenkins.example.com"
    private val unavailableWarning = "Desktop notifications unavailable. Watch results are unchanged."

    @TempDir
    lateinit var tempDir: Path

    private fun prepareConfigDir(extraJobsYaml: String = ""): Path {
        val configDir = tempDir.resolve("config")
        val profilesDir = Files.createDirectories(configDir.resolve("profiles"))
        Files.writeString(configDir.resolve("config.yaml"), "default_profile: work\n")
        val sb = StringBuilder()
        sb.appendLine("url: $baseUrl")
        sb.appendLine("user: jdoe")
        sb.appendLine("jobs:")
        sb.appendLine("  service-a:")
        sb.appendLine("    path: Platform/CI-Service-A")
        if (extraJobsYaml.isNotBlank()) {
            sb.appendLine(extraJobsYaml)
        }
        Files.writeString(profilesDir.resolve("work.yaml"), sb.toString())
        val creds = configDir.resolve("credentials.yaml")
        Files.writeString(
            creds,
            """
            profiles:
              work:
                origin: $baseUrl
                token: tok-secret-value
            """.trimIndent() + "\n",
        )
        runCatching {
            Files.setPosixFilePermissions(creds, PosixFilePermissions.fromString("rw-------"))
        }
        return configDir
    }

    private fun makeDeps(
        configDir: Path,
        mock: MockJenkinsServer,
        notifierFactory: () -> DesktopNotifier,
        nowMillis: () -> Long = { 1_000_000L },
        attemptTimeoutMillis: Long = 2_000L,
        drainTimeoutMillis: Long = 2_000L,
    ): CliDependencies =
        CliDependencies(
            configDirProvider = { configDir },
            envProvider = { emptyMap() },
            workingDirProvider = { tempDir },
            processRunner = JvmProcessRunner(),
            credentialStoreFactory = { dir -> FileCredentialStore(dir.resolve("credentials.yaml"), homeDir = tempDir) },
            clientFactory = { cfg -> JenkinsClient(cfg, engine = mock.engine) },
            sleepMillis = {},
            nowMillis = nowMillis,
            minPollIntervalMillis = 1L,
            isStdoutTty = { false },
            desktopNotifierFactory = notifierFactory,
            notificationAttemptTimeoutMillis = attemptTimeoutMillis,
            notificationDrainTimeoutMillis = drainTimeoutMillis,
        )

    private class RecordingNotifier(
        private val responder: (DesktopNotification, Long) -> NotificationDeliveryResult = { _, _ -> NotificationDeliveryResult.Delivered },
    ) : DesktopNotifier {
        val sent = CopyOnWriteArrayList<DesktopNotification>()

        override fun send(
            notification: DesktopNotification,
            timeoutMillis: Long,
        ): NotificationDeliveryResult {
            sent += notification
            return responder(notification, timeoutMillis)
        }
    }

    private fun runJson(
        number: Int,
        building: Boolean,
        result: String?,
        durationMillis: Long = 5_000L,
        user: String = "jdoe",
    ): String {
        val resultJson = if (result == null) "null" else "\"$result\""
        return """{"_class":"org.jenkinsci.plugins.workflow.job.WorkflowRun","number":$number,"building":$building,"result":$resultJson,"timestamp":1797516147105,"duration":$durationMillis,"actions":[{"causes":[{"_class":"hudson.model.Cause${'$'}UserIdCause","userId":"$user","userName":"$user"}]}]}"""
    }

    @Test
    @Spec("CLI-08", "CLI-09", "COMMANDS-10")
    fun `omitting notify disables notifier completely in both editions and bare flag matches explicit all`() {
        val configDir = prepareConfigDir()
        val mock =
            givenJenkins(baseUrl) {
                job("Platform/CI-Service-A") {
                    run(42, result = RunStatus.SUCCESS, duration = 134.seconds, user = "jdoe")
                }
            }

        for (readOnly in listOf(false, true)) {
            val initCount = AtomicInteger(0)
            val beforeUnflagged = mock.recordedRequests.size
            val unflagged =
                JnksCommand(
                    deps = makeDeps(configDir, mock, notifierFactory = { initCount.incrementAndGet(); RecordingNotifier() }),
                    readOnly = readOnly,
                ).test(listOf("run", "watch", "service-a#42", "--json"))
            assertEquals(0, unflagged.statusCode)
            assertEquals(0, initCount.get())
            val unflaggedReqCount = mock.recordedRequests.size - beforeUnflagged

            for (args in listOf(
                listOf("run", "watch", "--notify", "service-a#42", "--json"),
                listOf("run", "watch", "service-a#42", "--notify", "--json"),
                listOf("run", "watch", "service-a#42", "--notify=all", "--json"),
                listOf("run", "watch", "--notify", "--json", "--", "service-a#42"),
            )) {
                val recorder = RecordingNotifier()
                val beforeReqs = mock.recordedRequests.size
                val res =
                    JnksCommand(
                        deps = makeDeps(configDir, mock, notifierFactory = { recorder }),
                        readOnly = readOnly,
                    ).test(args)
                assertEquals(0, res.statusCode, "readOnly=$readOnly args=$args")
                assertEquals(unflagged.stdout, res.stdout, "stdout must match unflagged invocation exactly")
                assertEquals("", res.stderr)
                assertEquals(unflaggedReqCount, mock.recordedRequests.size - beforeReqs, "no extra Jenkins requests allowed")
                assertEquals(listOf(DesktopNotification("Jenkins CLI", "Build #42 on project service-a passed (2m 14s)")), recorder.sent)
            }
        }
    }

    @Test
    @Spec("COMMANDS-10", "CLI-09")
    fun `queue cancellation reports once in all mode and stays silent in failure mode`() {
        val configDir = prepareConfigDir()
        val mock =
            givenJenkins(baseUrl) {
                queueItem(id = 7L, jobPath = "Platform/CI-Service-A", cancelled = true)
            }

        val allRecorder = RecordingNotifier()
        val allRes = JnksCommand(makeDeps(configDir, mock, { allRecorder })).test(listOf("run", "watch", "service-a#q7", "--notify"))
        assertEquals(ExitCode.QUEUE_CANCELLED.code, allRes.statusCode)
        assertEquals(listOf(DesktopNotification("Jenkins CLI", "Queue #q7 on project service-a cancelled")), allRecorder.sent)

        val failRecorder = RecordingNotifier()
        val failRes = JnksCommand(makeDeps(configDir, mock, { failRecorder })).test(listOf("run", "watch", "service-a#q7", "--notify=failure"))
        assertEquals(ExitCode.QUEUE_CANCELLED.code, failRes.statusCode)
        assertTrue(failRecorder.sent.isEmpty())
    }

    @Test
    @Spec("COMMANDS-10", "CLI-09")
    fun `same build number on two branches groups into one summary without branch names and sequential passes emit in order`() {
        val configDir =
            prepareConfigDir(
                extraJobsYaml =
                    "  service-mb:\n" +
                        "    path: Platform/Service-MB",
            )

        // Two branches both fail #42 in the same pass.
        val mainPolls = AtomicInteger(0)
        val featPolls = AtomicInteger(0)
        val groupedMock =
            givenJenkins(baseUrl) {
                job("Platform/Service-MB") {
                    child("main") {
                        run(42, result = RunStatus.RUNNING, user = "jdoe")
                    }
                    child("feature/secret-branch") {
                        run(42, result = RunStatus.RUNNING, user = "jdoe")
                    }
                }
                dynamicEndpoint("/${JenkinsPathEncoder.buildPath("Platform/Service-MB", "main", 42)}/api/json") {
                    mainPolls.incrementAndGet()
                    200 to runJson(42, building = false, result = "FAILURE", durationMillis = 10_000L)
                }
                dynamicEndpoint("/${JenkinsPathEncoder.buildPath("Platform/Service-MB", "feature/secret-branch", 42)}/api/json") {
                    featPolls.incrementAndGet()
                    200 to runJson(42, building = false, result = "FAILURE", durationMillis = 12_000L)
                }
            }
        val groupRecorder = RecordingNotifier()
        val groupRes = JnksCommand(makeDeps(configDir, groupedMock, { groupRecorder })).test(listOf("run", "watch", "--notify=failure", "--json"))
        assertEquals(ExitCode.BUILD_FAILURE.code, groupRes.statusCode)
        assertEquals(1, mainPolls.get())
        assertEquals(1, featPolls.get())
        assertEquals(listOf(DesktopNotification("Jenkins CLI", "2 builds · 2 failed")), groupRecorder.sent)
        assertFalse(groupRecorder.sent.single().body.contains("secret-branch"))

        // One failure on pass 1, another on pass 2 -> two separate alerts in order.
        val devPolls = AtomicInteger(0)
        val seqMock =
            givenJenkins(baseUrl) {
                job("Platform/Service-MB") {
                    child("main") {
                        run(1, result = RunStatus.RUNNING, user = "jdoe")
                    }
                    child("dev") {
                        run(2, result = RunStatus.RUNNING, user = "jdoe")
                    }
                }
                dynamicEndpoint("/job/Platform/job/Service-MB/job/main/1/api/json") {
                    200 to runJson(1, building = false, result = "FAILURE", durationMillis = 5_000L)
                }
                dynamicEndpoint("/job/Platform/job/Service-MB/job/dev/2/api/json") {
                    if (devPolls.incrementAndGet() == 1) {
                        200 to runJson(2, building = true, result = null, durationMillis = 0L)
                    } else {
                        200 to runJson(2, building = false, result = "FAILURE", durationMillis = 8_000L)
                    }
                }
            }
        val seqRecorder = RecordingNotifier()
        val seqRes = JnksCommand(makeDeps(configDir, seqMock, { seqRecorder })).test(listOf("run", "watch", "--notify=failure", "--interval", "1ms"))
        assertEquals(ExitCode.BUILD_FAILURE.code, seqRes.statusCode)
        assertEquals(
            listOf(
                DesktopNotification("Jenkins CLI", "Build #1 on project service-mb failed (5s)"),
                DesktopNotification("Jenkins CLI", "Build #2 on project service-mb failed (8s)"),
            ),
            seqRecorder.sent,
        )
    }

    @Test
    @Spec("COMMANDS-10", "CLI-09")
    fun `queue handoff deduplicates against directly watched build number and downstream alone never notifies`() {
        val configDir =
            prepareConfigDir(
                extraJobsYaml =
                    "  service-e2e:\n" +
                        "    path: Platform/Service-E2E",
            )
        // Queue item 7 is discovered as pending (executableNumber = null), then hands off to build 42 on poll!
        val queueItemPolls = AtomicInteger(0)
        val mock =
            givenJenkins(baseUrl) {
                queueItem(id = 7L, jobPath = "Platform/CI-Service-A", executableNumber = null, user = "jdoe")
                job("Platform/CI-Service-A") {
                    run(42, result = RunStatus.RUNNING, user = "jdoe")
                }
                dynamicEndpoint("/queue/item/7/api/json") {
                    queueItemPolls.incrementAndGet()
                    200 to
                        """{"_class":"hudson.model.Queue${'$'}LeftItem","id":7,"cancelled":false,"task":{"name":"CI-Service-A","url":"$baseUrl/job/Platform/job/CI-Service-A/"},"executable":{"number":42,"url":"$baseUrl/job/Platform/job/CI-Service-A/42/"}}"""
                }
                dynamicEndpoint("/job/Platform/job/CI-Service-A/42/api/json") {
                    200 to runJson(42, building = false, result = "SUCCESS", durationMillis = 20_000L)
                }
            }
        val recorder = RecordingNotifier()
        val res = JnksCommand(makeDeps(configDir, mock, { recorder })).test(listOf("run", "watch", "--notify", "--interval", "1ms"))
        assertEquals(ExitCode.SUCCESS.code, res.statusCode)
        assertTrue(queueItemPolls.get() >= 1, "queue item 7 must actually be polled")
        assertTrue(mock.recordedRequests.any { it.url.contains("/queue/item/7/api/json") })
        assertTrue(mock.recordedRequests.any { it.url.contains("/job/Platform/job/CI-Service-A/42/api/json") })
        assertEquals(listOf(DesktopNotification("Jenkins CLI", "Build #42 on project service-a passed (20s)")), recorder.sent)

        // Discovered downstream failure alone never triggers a notification (COMMANDS-10).
        val dsMock =
            givenJenkins(baseUrl) {
                job("Platform/CI-Service-A") {
                    run(50, result = RunStatus.SUCCESS, duration = 12.seconds, user = "jdoe")
                }
                job("Platform/Service-E2E") {
                    run(
                        9,
                        result = RunStatus.FAILURE,
                        duration = 3.seconds,
                        user = null,
                        upstreamProject = "Platform/CI-Service-A",
                        upstreamBuild = 50,
                    )
                }
            }
        val dsFailRecorder = RecordingNotifier()
        val dsFailRes = JnksCommand(makeDeps(configDir, dsMock, { dsFailRecorder })).test(listOf("run", "watch", "service-a#50", "--notify=failure"))
        assertEquals(ExitCode.SUCCESS.code, dsFailRes.statusCode)
        assertTrue(dsFailRecorder.sent.isEmpty(), "downstream FAILURE alone must not notify for SUCCESS parent")

        val dsAllRecorder = RecordingNotifier()
        val dsAllRes = JnksCommand(makeDeps(configDir, dsMock, { dsAllRecorder })).test(listOf("run", "watch", "service-a#50", "--notify"))
        assertEquals(ExitCode.SUCCESS.code, dsAllRes.statusCode)
        assertEquals(listOf(DesktopNotification("Jenkins CLI", "Build #50 on project service-a passed (12s)")), dsAllRecorder.sent)
    }

    @Test
    @Spec("COMMANDS-10", "IO-04")
    fun `save errors preserve build notification eligibility and keep exit code 15`() {
        val configDir = prepareConfigDir()
        val failSaveTarget = Files.createDirectories(tempDir.resolve("save-fail"))
        val failMock =
            givenJenkins(baseUrl) {
                job("Platform/CI-Service-A") {
                    run(42, result = RunStatus.FAILURE, duration = 9.seconds, user = "jdoe")
                }
                rawBytesEndpoint("/job/Platform/job/CI-Service-A/42/consoleText", ByteArray(0), status = 500)
            }
        val failRecorder = RecordingNotifier()
        val failRes =
            JnksCommand(makeDeps(configDir, failMock, { failRecorder })).test(
                listOf("run", "watch", "service-a#42", "--save", failSaveTarget.toString(), "--notify=failure", "--json"),
            )
        assertEquals(ExitCode.RUNTIME_ERROR.code, failRes.statusCode)
        val failJson = JsonCodec.decode(RunWatchJson.serializer(), failRes.stdout)
        assertEquals(RunStatus.FAILURE, failJson.results.single().status)
        assertNotNull(failJson.results.single().saveError)
        assertEquals(listOf(DesktopNotification("Jenkins CLI", "Build #42 on project service-a failed (9s)")), failRecorder.sent)

        // Success + save error -> silent in failure mode, exit 15.
        val okSaveTarget = Files.createDirectories(tempDir.resolve("save-ok-fail"))
        val okMock =
            givenJenkins(baseUrl) {
                job("Platform/CI-Service-A") {
                    run(43, result = RunStatus.SUCCESS, duration = 4.seconds, user = "jdoe")
                }
                rawBytesEndpoint("/job/Platform/job/CI-Service-A/43/consoleText", ByteArray(0), status = 500)
            }
        val okRecorder = RecordingNotifier()
        val okRes =
            JnksCommand(makeDeps(configDir, okMock, { okRecorder })).test(
                listOf("run", "watch", "service-a#43", "--save", okSaveTarget.toString(), "--notify=failure", "--json"),
            )
        assertEquals(ExitCode.RUNTIME_ERROR.code, okRes.statusCode)
        val okJson = JsonCodec.decode(RunWatchJson.serializer(), okRes.stdout)
        assertEquals(RunStatus.SUCCESS, okJson.results.single().status)
        assertNotNull(okJson.results.single().saveError)
        assertTrue(okRecorder.sent.isEmpty())
    }

    @Test
    @Spec("COMMANDS-10", "COMMANDS-07")
    fun `invalid result retry and isolated error emit only confirmed terminal results`() {
        val configDir =
            prepareConfigDir(
                extraJobsYaml =
                    "  service-b:\n" +
                        "    path: Platform/CI-Service-B",
            )
        val retryCalls = AtomicInteger(0)
        val retryMock =
            givenJenkins(baseUrl) {
                job("Platform/CI-Service-A") {
                    run(1, result = RunStatus.SUCCESS, duration = 3.seconds, user = "jdoe")
                }
                dynamicEndpoint("/job/Platform/job/CI-Service-A/1/api/json") {
                    if (retryCalls.incrementAndGet() == 1) {
                        200 to runJson(1, building = false, result = null, durationMillis = 3_000L)
                    } else {
                        200 to runJson(1, building = false, result = "SUCCESS", durationMillis = 3_000L)
                    }
                }
            }
        val retryRecorder = RecordingNotifier()
        val retryRes = JnksCommand(makeDeps(configDir, retryMock, { retryRecorder })).test(listOf("run", "watch", "service-a#1", "--notify", "--interval", "1ms"))
        assertEquals(0, retryRes.statusCode)
        assertEquals(2, retryCalls.get())
        assertEquals(listOf(DesktopNotification("Jenkins CLI", "Build #1 on project service-a passed (3s)")), retryRecorder.sent)

        // One isolated 404 error alongside an unstable build -> only unstable notifies, exit 14 precedence kept.
        val mixedMock =
            givenJenkins(baseUrl) {
                job("Platform/CI-Service-A") {
                    run(10, result = RunStatus.RUNNING, user = "jdoe")
                }
                job("Platform/CI-Service-B") {
                    run(20, result = RunStatus.RUNNING, user = "jdoe")
                }
                dynamicEndpoint("/job/Platform/job/CI-Service-A/10/api/json") {
                    200 to runJson(10, building = false, result = "UNSTABLE", durationMillis = 6_000L)
                }
                rawBytesEndpoint("/job/Platform/job/CI-Service-B/20/api/json", ByteArray(0), status = 404)
            }
        val mixedRecorder = RecordingNotifier()
        val mixedRes = JnksCommand(makeDeps(configDir, mixedMock, { mixedRecorder })).test(listOf("run", "watch", "--notify=failure", "--interval", "1ms"))
        assertEquals(ExitCode.NOT_FOUND.code, mixedRes.statusCode)
        assertEquals(listOf(DesktopNotification("Jenkins CLI", "Build #10 on project service-a unstable (6s)")), mixedRecorder.sent)
    }

    @Test
    @Spec("COMMANDS-10", "CLI-09")
    fun `empty watch expired queue and timeout alone emit zero alerts and unmapped job uses Build fallback`() {
        val configDir = prepareConfigDir()
        val initCalls = AtomicInteger(0)

        // Empty watch -> exit 6, zero alerts.
        val emptyMock =
            givenJenkins(baseUrl) {
                job("Platform/CI-Service-A") {
                    run(1, result = RunStatus.SUCCESS, user = "jdoe")
                }
            }
        val emptyRes =
            JnksCommand(makeDeps(configDir, emptyMock, { initCalls.incrementAndGet(); RecordingNotifier() }))
                .test(listOf("run", "watch", "--notify"))
        assertEquals(ExitCode.NOTHING_TO_WATCH.code, emptyRes.statusCode)

        // Expired queue -> exit 14, zero alerts.
        val expiredMock =
            givenJenkins(baseUrl) {
                rawBytesEndpoint("/queue/item/99/api/json", ByteArray(0), status = 404)
            }
        val expiredExit =
            executeWithExitTrap(
                JnksCommand(makeDeps(configDir, expiredMock, { initCalls.incrementAndGet(); RecordingNotifier() })),
                arrayOf("run", "watch", "service-a#q99", "--notify"),
            )
        assertEquals(ExitCode.NOT_FOUND.code, expiredExit)

        // Timeout alone -> exit 7, zero alerts.
        val clock = AtomicLong(1_000L)
        val timeoutMock =
            givenJenkins(baseUrl) {
                job("Platform/CI-Service-A") {
                    run(5, result = RunStatus.RUNNING, user = "jdoe")
                }
            }
        val timeoutRes =
            JnksCommand(
                makeDeps(
                    configDir = configDir,
                    mock = timeoutMock,
                    notifierFactory = { initCalls.incrementAndGet(); RecordingNotifier() },
                    nowMillis = { clock.getAndAdd(10_000L) },
                ),
            ).test(listOf("run", "watch", "service-a#5", "--timeout", "1s", "--notify"))
        assertEquals(ExitCode.WATCH_TIMEOUT.code, timeoutRes.statusCode)
        assertEquals(0, initCalls.get())

        // Unmapped nested job falls back to "Build".
        val unmappedMock =
            givenJenkins(baseUrl) {
                job("Secret/Nested/Internal-Job") {
                    run(8, result = RunStatus.SUCCESS, duration = 2.seconds, user = "jdoe")
                }
            }
        val unmappedRecorder = RecordingNotifier()
        val unmappedRes =
            JnksCommand(makeDeps(configDir, unmappedMock, { unmappedRecorder }))
                .test(listOf("run", "watch", "Secret/Nested/Internal-Job#8", "--notify"))
        assertEquals(0, unmappedRes.statusCode)
        assertEquals(listOf(DesktopNotification("Jenkins CLI", "Build #8 passed (2s)")), unmappedRecorder.sent)
    }

    @Test
    @Spec("CLI-09", "RELEASE-05", "COMMANDS-10")
    fun `hung notifier never blocks polling, adversarial alias is sanitized, quiet warns once, and run start never notifies`() {
        // Hung backend while second target is pending -> polling continues, bounded shutdown, one warning.
        val configDir =
            prepareConfigDir(
                extraJobsYaml =
                    "  service-b:\n" +
                        "    path: Platform/CI-Service-B",
            )
        val bPolls = AtomicInteger(0)
        val hungMock =
            givenJenkins(baseUrl) {
                job("Platform/CI-Service-A") {
                    run(1, result = RunStatus.RUNNING, user = "jdoe")
                }
                job("Platform/CI-Service-B") {
                    run(2, result = RunStatus.RUNNING, user = "jdoe")
                }
                dynamicEndpoint("/job/Platform/job/CI-Service-A/1/api/json") {
                    200 to runJson(1, building = false, result = "FAILURE", durationMillis = 1_000L)
                }
                dynamicEndpoint("/job/Platform/job/CI-Service-B/2/api/json") {
                    if (bPolls.incrementAndGet() == 1) {
                        200 to runJson(2, building = true, result = null, durationMillis = 0L)
                    } else {
                        200 to runJson(2, building = false, result = "SUCCESS", durationMillis = 1_000L)
                    }
                }
            }
        val hungUnflaggedRes =
            JnksCommand(makeDeps(configDir = configDir, mock = hungMock, notifierFactory = { error("must not run") }))
                .test(listOf("run", "watch", "-q", "--interval", "1ms"))
        // Rebuild fresh mock so both invocations see identical poll progression; gate pass 2 on started latch!
        val hungPolls = AtomicInteger(0)
        val pass2SawBlockedSend = java.util.concurrent.atomic.AtomicBoolean(false)
        val started = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val hungMock2 =
            givenJenkins(baseUrl) {
                job("Platform/CI-Service-A") {
                    run(1, result = RunStatus.RUNNING, user = "jdoe")
                }
                job("Platform/CI-Service-B") {
                    run(2, result = RunStatus.RUNNING, user = "jdoe")
                }
                dynamicEndpoint("/job/Platform/job/CI-Service-A/1/api/json") {
                    200 to runJson(1, building = false, result = "FAILURE", durationMillis = 1_000L)
                }
                dynamicEndpoint("/job/Platform/job/CI-Service-B/2/api/json") {
                    if (hungPolls.incrementAndGet() == 1) {
                        200 to runJson(2, building = true, result = null, durationMillis = 0L)
                    } else {
                        pass2SawBlockedSend.set(started.await(2, TimeUnit.SECONDS))
                        200 to runJson(2, building = false, result = "SUCCESS", durationMillis = 1_000L)
                    }
                }
            }
        val hungNotifier =
            object : DesktopNotifier {
                override fun send(
                    notification: DesktopNotification,
                    timeoutMillis: Long,
                ): NotificationDeliveryResult {
                    started.countDown()
                    try {
                        Thread.sleep(10_000L)
                    } catch (_: InterruptedException) {
                        interrupted.countDown()
                        return NotificationDeliveryResult.Failed("secret-interrupted")
                    }
                    return NotificationDeliveryResult.Delivered
                }
            }
        val hungRes =
            JnksCommand(
                makeDeps(
                    configDir = configDir,
                    mock = hungMock2,
                    notifierFactory = { hungNotifier },
                    attemptTimeoutMillis = 150L,
                    drainTimeoutMillis = 150L,
                ),
            ).test(listOf("run", "watch", "--notify", "-q", "--interval", "1ms"))
        assertEquals(ExitCode.BUILD_FAILURE.code, hungRes.statusCode)
        assertEquals(hungUnflaggedRes.stdout, hungRes.stdout)
        assertTrue(pass2SawBlockedSend.get(), "second target must poll while notifier send() is blocked")
        assertTrue(interrupted.await(2, TimeUnit.SECONDS))
        assertEquals(1, hungRes.stderr.lines().count { it.contains(unavailableWarning) }, hungRes.stderr)
        assertFalse(hungRes.stderr.contains("secret-interrupted"))
        assertTrue(hungPolls.get() >= 2, "second target must keep polling while notifier hangs")

        // Invalid alias rejected cleanly with exit 10 before notifier activity; valid long alias + secret backend error stay safe.
        val badAliasConfigDir = tempDir.resolve("bad-alias-config")
        val badAliasProfiles = Files.createDirectories(badAliasConfigDir.resolve("profiles"))
        Files.writeString(badAliasConfigDir.resolve("config.yaml"), "default_profile: work\n")
        Files.writeString(
            badAliasProfiles.resolve("work.yaml"),
            "url: $baseUrl\n" +
                "user: jdoe\n" +
                "jobs:\n" +
                "  \"a$(id)\\\"<b>\\u001B]52;c;evil\\u0007\\u202E\":\n" +
                "    path: Platform/CI-Service-A\n",
        )
        val badCreds = badAliasConfigDir.resolve("credentials.yaml")
        Files.writeString(badCreds, "profiles:\n  work:\n    origin: $baseUrl\n    token: tok-secret\n")
        runCatching { Files.setPosixFilePermissions(badCreds, PosixFilePermissions.fromString("rw-------")) }

        val badAliasInit = AtomicInteger(0)
        val badAliasMock = givenJenkins(baseUrl) { job("Platform/CI-Service-A") { run(42, result = RunStatus.FAILURE, user = "jdoe") } }
        val badAliasExit =
            executeWithExitTrap(
                JnksCommand(makeDeps(badAliasConfigDir, badAliasMock, { badAliasInit.incrementAndGet(); RecordingNotifier() })),
                arrayOf("run", "watch", "Platform/CI-Service-A#42", "-q", "--notify"),
            )
        assertEquals(ExitCode.USAGE_OR_VALIDATION.code, badAliasExit)
        assertEquals(0, badAliasInit.get())

        val advRecorder = RecordingNotifier { _, _ -> NotificationDeliveryResult.Failed("secret-backend-token-999") }
        val advRes =
            JnksCommand(makeDeps(configDir, badAliasMock, { advRecorder }))
                .test(listOf("run", "watch", "Platform/CI-Service-A#42", "-q", "--notify"))
        assertEquals(ExitCode.BUILD_FAILURE.code, advRes.statusCode)
        assertEquals(listOf(DesktopNotification("Jenkins CLI", "Build #42 on project service-a failed (10s)")), advRecorder.sent)
        assertTrue(advRes.stderr.contains(unavailableWarning))
        assertFalse(advRes.stderr.contains("secret-backend-token-999"))

        // Full edition `run start --watch` triggers zero desktop activity.
        val triggerCalls = AtomicInteger(0)
        val triggerMock =
            givenJenkins(baseUrl) {
                job("Platform/CI-Service-A") {
                    run(99, result = RunStatus.RUNNING, user = "jdoe")
                }
                triggerReturnsQueueId("Platform/CI-Service-A", queueId = 55L)
                queueItem(id = 55L, jobPath = "Platform/CI-Service-A", executableNumber = 99)
                dynamicEndpoint("/job/Platform/job/CI-Service-A/99/api/json") {
                    200 to runJson(99, building = false, result = "SUCCESS", durationMillis = 1_000L)
                }
            }
        val startRes =
            JnksCommand(
                deps = makeDeps(configDir, triggerMock, notifierFactory = { triggerCalls.incrementAndGet(); RecordingNotifier() }),
                readOnly = false,
            ).test(listOf("run", "start", "service-a", "--watch", "--interval", "1ms"))
        assertEquals(0, startRes.statusCode)
        assertEquals(0, triggerCalls.get())
    }

    @Test
    @Spec("CLI-08", "IO-04")
    fun `watch --save with --notify writes byte-identical archive contents to unflagged watch`() {
        val configDir = prepareConfigDir()
        val mock =
            givenJenkins(baseUrl) {
                job("Platform/CI-Service-A") {
                    run(42, result = RunStatus.SUCCESS, duration = 12.seconds, user = "jdoe")
                }
            }
        val unflaggedDir = tempDir.resolve("save-parity-unflagged")
        val flaggedDir = tempDir.resolve("save-parity-flagged")

        val unflaggedRes =
            JnksCommand(makeDeps(configDir, mock, { error("must not run") }))
                .test(listOf("run", "watch", "service-a#42", "--save", unflaggedDir.toString(), "--json"))
        val recorder = RecordingNotifier()
        val flaggedRes =
            JnksCommand(makeDeps(configDir, mock, { recorder }))
                .test(listOf("run", "watch", "service-a#42", "--save", flaggedDir.toString(), "--notify", "--json"))

        assertEquals(0, unflaggedRes.statusCode)
        assertEquals(0, flaggedRes.statusCode)
        assertEquals(listOf(DesktopNotification("Jenkins CLI", "Build #42 on project service-a passed (12s)")), recorder.sent)

        val unflaggedFiles = Files.walk(unflaggedDir).use { s -> s.filter(Files::isRegularFile).map { unflaggedDir.relativize(it).toString() }.sorted().toList() }
        val flaggedFiles = Files.walk(flaggedDir).use { s -> s.filter(Files::isRegularFile).map { flaggedDir.relativize(it).toString() }.sorted().toList() }
        assertEquals(unflaggedFiles, flaggedFiles)
        assertTrue(unflaggedFiles.contains("metadata.json"))
        for (rel in unflaggedFiles) {
            assertTrue(
                Files.readAllBytes(unflaggedDir.resolve(rel)).contentEquals(Files.readAllBytes(flaggedDir.resolve(rel))),
                "Saved archive file '$rel' differs between unflagged and --notify watch",
            )
        }
    }
}

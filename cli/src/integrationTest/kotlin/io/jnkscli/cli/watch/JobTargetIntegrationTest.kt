package io.jnkscli.cli.watch

import io.jnkscli.cli.CliDependencies
import io.jnkscli.cli.RunWatchJson
import io.jnkscli.cli.StatusSnapshotJson
import io.jnkscli.cli.milestone2.TriggerIntegrationHarness
import io.jnkscli.core.io.JsonCodec
import io.jnkscli.core.model.DesktopNotification
import io.jnkscli.core.model.DesktopNotifier
import io.jnkscli.core.model.ExitCode
import io.jnkscli.core.model.NotificationDeliveryResult
import io.jnkscli.core.model.RunStatus
import io.jnkscli.core.model.Spec
import io.jnkscli.jenkins.fixtures.MockJenkinsServer
import io.jnkscli.jenkins.fixtures.givenJenkins
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `status -j`, `run watch -j` and `run watch -j --follow` against a multibranch job that changes over time. */
@Spec("COMMANDS-07", "COMMANDS-10", "COMMANDS-11", "COMMANDS-12", "CLI-02", "IO-04")
class JobTargetIntegrationTest : TriggerIntegrationHarness() {
    private val treeApi = "/job/Platform/job/CI-Service-A/api/json"
    private val twoJobs = "jobs:\n  service-a: { path: $svc }\n  e2e: { path: Platform/E2E }\n"

    /** A build on [branch], running from [startsAt] until [endsAt] on the test clock (milliseconds). */
    private class TimedBuild(
        val branch: String,
        val number: Int,
        val startsAt: Long,
        val endsAt: Long,
        val result: String = "SUCCESS",
    ) {
        fun json(now: Long): String {
            val building = now < endsAt
            val shown = if (building) "null" else "\"$result\""
            val duration = if (building) 0 else endsAt - startsAt
            return """{"number":$number,"building":$building,"result":$shown,"timestamp":$startsAt,"duration":$duration,"actions":[]}"""
        }
    }

    private class Timeline(
        private val builds: List<TimedBuild>,
    ) {
        var now = 100_000L
        var outage: LongRange = LongRange.EMPTY

        fun tree(): Pair<Int, String> {
            if (now in outage) return 503 to "restarting"
            val branches =
                builds.filter { it.startsAt <= now }.groupBy(TimedBuild::branch).entries.joinToString(",") { (branch, started) ->
                    val newestFirst = started.sortedByDescending(TimedBuild::number).joinToString(",") { it.json(now) }
                    """{"_class":"org.jenkinsci.plugins.workflow.job.WorkflowJob","name":"$branch","builds":[$newestFirst]}"""
                }
            return 200 to
                """{"_class":"org.jenkinsci.plugins.workflow.multibranch.WorkflowMultiBranchProject","name":"CI-Service-A","fullName":"Platform/CI-Service-A","jobs":[$branches]}"""
        }

        fun buildJson(
            branch: String,
            number: Int,
        ): String = builds.first { it.branch == branch && it.number == number }.json(now)

        fun server(): MockJenkinsServer =
            givenJenkins {
                dynamicEndpoint("/job/Platform/job/CI-Service-A/api/json", handler = ::tree)
                builds.forEach { build ->
                    rawEndpoint("/job/Platform/job/CI-Service-A/job/${build.branch}/${build.number}/consoleText", "log\n")
                    dynamicEndpoint("/job/Platform/job/CI-Service-A/job/${build.branch}/${build.number}/api/json") {
                        if (now in outage) 503 to "restarting" else 200 to build.json(now)
                    }
                }
            }
    }

    private fun timedDeps(
        home: Path,
        timeline: Timeline,
        notifier: () -> DesktopNotifier = { error("unexpected desktop notification") },
    ): CliDependencies =
        deps(home, timeline.server(), sleep = { timeline.now += it }, now = { timeline.now }, notifier = notifier)

    private fun follow(
        deps: CliDependencies,
        vararg extra: String,
    ) = capture(deps, "run", "watch", "-j", "service-a", "--follow", "--interval", "20s", *extra)

    private fun decodeLines(out: String): List<RunWatchJson> =
        out.lines().filter(String::isNotBlank).map { JsonCodec.decode(RunWatchJson.serializer(), it) }

    @Test
    fun `status narrows to one job or branch and --all adds successful runs`(@TempDir home: Path) {
        val timeline =
            Timeline(
                listOf(
                    TimedBuild("develop", 7, startsAt = 10_000, endsAt = 20_000),
                    TimedBuild("develop", 8, startsAt = 30_000, endsAt = 40_000, result = "FAILURE"),
                    TimedBuild("MR-1", 3, startsAt = 50_000, endsAt = 60_000, result = "UNSTABLE"),
                    TimedBuild("MR-1", 4, startsAt = 90_000, endsAt = 900_000),
                ),
            )
        val mock = timeline.server()
        val d = deps(home, mock, twoJobs, now = { timeline.now })

        fun snapshot(vararg args: String): StatusSnapshotJson {
            val (rc, out, err) = capture(d, "status", "--json", *args)
            assertEquals(0, rc, err)
            return JsonCodec.decode(StatusSnapshotJson.serializer(), out)
        }

        val job = snapshot("-j", "service-a")
        assertEquals("service-a", job.target)
        assertEquals(listOf("service-a:MR-1#4"), job.active.map { it.runId })
        assertEquals(listOf("service-a:MR-1#3", "service-a:develop#8"), job.recentFailures.map { it.runId })
        assertEquals(emptyList(), job.recentRuns)
        assertFalse(mock.recordedRequests.any { "/E2E/" in it.url }, "other jobs must not be read")

        val branch = snapshot("-j", "service-a", "-b", "develop", "--all")
        assertEquals("service-a:develop", branch.target)
        assertEquals(emptyList(), branch.active)
        assertEquals(listOf("service-a:develop#8"), branch.recentFailures.map { it.runId })
        assertEquals(listOf("service-a:develop#8", "service-a:develop#7"), branch.recentRuns.map { it.runId })
        assertEquals(1, snapshot("-j", "service-a", "-b", "develop", "--all", "--limit", "1").recentRuns.size)

        val (_, human, _) = capture(d, "status", "-j", "service-a", "-b", "develop", "--all")
        assertTrue("Job: service-a:develop" in human && "Recent runs (2):" in human, human)
        val (_, quiet, _) = capture(d, "-q", "status", "-j", "service-a", "-b", "develop", "--all")
        assertEquals("service-a:develop#8 failure\nservice-a:develop#7 success\n", quiet.replace("\r\n", "\n"))
    }

    @Test
    fun `status works for a job that is not configured`(@TempDir home: Path) {
        val timeline = Timeline(listOf(TimedBuild("develop", 8, startsAt = 30_000, endsAt = 40_000, result = "FAILURE")))
        val d = deps(home, timeline.server(), "jobs: {}\n", now = { timeline.now })
        val (rc, out, err) = capture(d, "status", "-j", svc)
        assertEquals(0, rc, err)
        assertTrue("$svc:develop#8" in out, out)
    }

    @Test
    fun `queued builds are found under any name for the job, and a repository scan is not a build`(@TempDir home: Path) {
        val timeline = Timeline(listOf(TimedBuild("MR-1", 3, startsAt = 50_000, endsAt = 60_000)))
        val scan = queueEntry(70, "/job/Platform/job/CI-Service-A/")
        val build = queueEntry(71, "/job/Platform/job/CI-Service-A/job/MR-1/")
        var queue = "$scan,$build"
        val mock =
            givenJenkins {
                dynamicEndpoint(treeApi, handler = timeline::tree)
                rawEndpoint(
                    "/job/Platform/job/CI-Service-A/job/MR-1/api/json",
                    """{"_class":"org.jenkinsci.plugins.workflow.job.WorkflowJob","name":"MR-1","fullName":"$svc/MR-1","builds":[]}""",
                )
                rawEndpoint("/job/Platform/job/CI-Service-A/job/MR-1/3/api/json", timeline.buildJson("MR-1", 3))
                dynamicEndpoint("/queue/api/json") { 200 to """{"items":[$queue]}""" }
            }
        val d = deps(home, mock, "jobs:\n  hotfix: { path: $svc/MR-1 }\n  service-a: { path: $svc }\n", now = { timeline.now })

        fun active(
            vararg args: String,
            deps: CliDependencies = d,
        ): List<String> {
            val (rc, out, err) = capture(deps, "status", "--json", *args)
            assertEquals(0, rc, err)
            return JsonCodec.decode(StatusSnapshotJson.serializer(), out).active.map { it.runId }
        }
        assertEquals(listOf("service-a:MR-1#q71"), active("-j", "service-a"))
        assertEquals(listOf("service-a:MR-1#q71"), active("-j", "service-a", "-b", "MR-1"))
        assertEquals(listOf("hotfix#q71"), active("-j", "hotfix"))
        assertEquals(listOf("hotfix#q71"), active())
        val unconfigured = deps(home.resolve("other"), mock, "jobs: {}\n", now = { timeline.now })
        assertEquals(listOf("$svc:MR-1#q71"), active("-j", svc, deps = unconfigured))

        queue = scan
        val (rc, out, err) = capture(d, "run", "watch", "-j", "service-a", "--timeout", "1m")
        assertEquals(0, rc, err)
        assertTrue(out.startsWith("service-a:MR-1#3"), "must not wait for the scan: $out$err")
    }

    private fun queueEntry(
        id: Int,
        path: String,
    ) = """{"id":$id,"cancelled":false,"inQueueSince":99000,"task":{"name":"x","url":"https://jenkins.example.com$path"},"actions":[]}"""

    @Test
    fun `selection mistakes exit 10 before any request and unknown jobs exit 14`(@TempDir home: Path) {
        val mock = givenJenkins { }
        val d = deps(home, mock)
        val mistakes =
            listOf(
                listOf("status", "-b", "develop"),
                listOf("run", "watch", "-b", "develop"),
                listOf("run", "watch", "--follow"),
                listOf("run", "watch", "service-a#1", "-j", "service-a"),
                listOf("run", "watch", "service-a#1", "--follow"),
            )
        for (args in mistakes) {
            assertEquals(ExitCode.USAGE_OR_VALIDATION.code, capture(d, *args.toTypedArray()).first, "$args")
        }
        assertEquals(emptyList(), mock.recordedRequests)

        for (args in listOf(listOf("status"), listOf("run", "watch"), listOf("run", "watch", "--follow"))) {
            val (rc, _, err) = capture(d, *args.toTypedArray(), "-j", "Nope")
            assertEquals(ExitCode.NOT_FOUND.code, rc, "$args: $err")
        }
    }

    @Test
    fun `watch -j picks the latest build, waits for it, and alerts`(@TempDir home: Path) {
        val timeline =
            Timeline(
                listOf(
                    TimedBuild("develop", 7, startsAt = 10_000, endsAt = 20_000),
                    TimedBuild("MR-1", 4, startsAt = 90_000, endsAt = 150_000, result = "FAILURE"),
                ),
            )
        val alerts = CopyOnWriteArrayList<String>()
        val d = timedDeps(home, timeline, recording(alerts))

        val (rc, out, err) = capture(d, "run", "watch", "-j", "service-a", "--notify")
        assertEquals(ExitCode.BUILD_FAILURE.code, rc, err)
        assertTrue(out.startsWith("service-a:MR-1#4"), out)
        assertTrue("Watching service-a:MR-1#4" in err, err)
        assertEquals(listOf("Build #4 on project service-a failed (1m 0s)"), alerts)

        val (branchRc, branchOut, _) = capture(d, "run", "watch", "-j", "service-a", "-b", "develop", "--json")
        assertEquals(0, branchRc)
        assertEquals("service-a:develop#7", JsonCodec.decode(RunWatchJson.serializer(), branchOut).results.single().runId)
    }

    @Test
    fun `watch -j exits 6 when the job has no builds`(@TempDir home: Path) {
        val mock = givenJenkins { rawEndpoint(treeApi, """{"name":"CI-Service-A","fullName":"$svc","builds":[]}""") }
        assertEquals(ExitCode.NOTHING_TO_WATCH.code, capture(deps(home, mock), "run", "watch", "-j", "service-a").first)
    }

    @Test
    fun `follow reports active and new builds once each, on every branch, and never earlier ones`(@TempDir home: Path) {
        val timeline =
            Timeline(
                listOf(
                    TimedBuild("develop", 7, startsAt = 10_000, endsAt = 20_000, result = "FAILURE"),
                    TimedBuild("develop", 8, startsAt = 90_000, endsAt = 130_000),
                    // Starts and finishes between two passes.
                    TimedBuild("develop", 9, startsAt = 142_000, endsAt = 145_000, result = "UNSTABLE"),
                    // The first build of a branch that did not exist when the watch started.
                    TimedBuild("MR-2", 1, startsAt = 170_000, endsAt = 210_000, result = "FAILURE"),
                ),
            )
        val alerts = CopyOnWriteArrayList<String>()
        val (rc, out, err) = follow(timedDeps(home, timeline, recording(alerts)), "--timeout", "5m", "--notify", "--json")

        assertEquals(ExitCode.BUILD_FAILURE.code, rc, err)
        val reported = decodeLines(out).flatMap(RunWatchJson::results)
        assertEquals(
            listOf(
                "service-a:develop#8" to RunStatus.SUCCESS,
                "service-a:develop#9" to RunStatus.UNSTABLE,
                "service-a:MR-2#1" to RunStatus.FAILURE,
            ),
            reported.map { it.runId to it.status },
        )
        assertEquals(3, alerts.size, "$alerts")
        assertEquals(400_000L, timeline.now, "must stop exactly at --timeout")
        assertTrue("Following service-a (1 active)" in err, err)
    }

    @Test
    fun `follow honours -b, saves each build, and reports what is still running at the timeout`(@TempDir home: Path) {
        val timeline =
            Timeline(
                listOf(
                    TimedBuild("develop", 8, startsAt = 90_000, endsAt = 110_000, result = "FAILURE"),
                    TimedBuild("MR-2", 1, startsAt = 90_000, endsAt = 900_000),
                ),
            )
        val (rc, out, err) = follow(timedDeps(home, timeline), "-b", "MR-2", "--timeout", "1m")
        assertEquals(ExitCode.WATCH_TIMEOUT.code, rc, err)
        assertTrue("service-a:MR-2#1" in out && "develop" !in out, out)

        val idle = Timeline(listOf(TimedBuild("develop", 7, startsAt = 10_000, endsAt = 20_000, result = "FAILURE")))
        val idleRun = follow(timedDeps(home, idle), "--timeout", "1m")
        assertEquals(ExitCode.NOTHING_TO_WATCH.code, idleRun.first, "finished builds are not news: ${idleRun.second}")

        val saved = home.resolve("saved")
        val saving = Timeline(listOf(TimedBuild("develop", 8, startsAt = 90_000, endsAt = 110_000)))
        val savingRun = follow(timedDeps(home, saving), "--timeout", "1m", "--save", saved.toString(), "--json")
        val savedTo = decodeLines(savingRun.second).single().results.single().savedTo
        assertTrue(savedTo != null && Path.of(savedTo).parent == saved && Path.of(savedTo).exists(), savingRun.toString())
    }

    @Test
    fun `follow survives an outage and gives up on a lasting one`(@TempDir home: Path) {
        fun timeline() =
            Timeline(
                listOf(
                    TimedBuild("develop", 7, startsAt = 10_000, endsAt = 20_000),
                    TimedBuild("develop", 8, startsAt = 200_000, endsAt = 300_000),
                ),
            )
        val short = timeline().apply { outage = 110_000L..400_000L }
        val (rc, out, err) = follow(timedDeps(home, short), "--timeout", "10m")
        assertEquals(0, rc, err)
        assertTrue("service-a:develop#8" in out, out)
        assertTrue("could not look for new builds of service-a (retry 1/30)" in err, err)

        val lasting = timeline().apply { outage = 110_000L..Long.MAX_VALUE }
        val (lastingRc, _, lastingErr) = follow(timedDeps(home, lasting))
        assertEquals(ExitCode.RUNTIME_ERROR.code, lastingRc, lastingErr)
        assertTrue("(retry 30/30)" in lastingErr, lastingErr)
    }

    private fun recording(alerts: MutableList<String>): () -> DesktopNotifier =
        {
            object : DesktopNotifier {
                override fun send(
                    notification: DesktopNotification,
                    timeoutMillis: Long,
                ): NotificationDeliveryResult {
                    alerts += notification.body
                    return NotificationDeliveryResult.Delivered
                }
            }
        }
}

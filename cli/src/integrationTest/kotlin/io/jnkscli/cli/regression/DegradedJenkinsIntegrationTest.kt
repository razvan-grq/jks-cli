package io.jnkscli.cli.regression

import io.jnkscli.cli.*
import io.jnkscli.cli.milestone2.TriggerIntegrationHarness
import io.jnkscli.core.io.JsonCodec
import io.jnkscli.core.model.ExitCode
import io.jnkscli.core.model.RunStatus
import io.jnkscli.core.model.SavedRunMetadata
import io.jnkscli.core.model.Spec
import io.jnkscli.jenkins.fixtures.JenkinsServerBuilder
import io.jnkscli.jenkins.fixtures.givenJenkins
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Runs the CLI against a Jenkins that is only partly healthy: unreadable sibling jobs, outages in the
 * middle of a build, sign-on redirects, and downstream jobs busier than one page of builds.
 */
@Spec("COMMANDS-01", "COMMANDS-04", "COMMANDS-06", "COMMANDS-07", "AUTH-03", "CLI-02", "IO-04")
class DegradedJenkinsIntegrationTest : TriggerIntegrationHarness() {
    private val e2e = "Platform/E2E"
    private val e2eJobApi = "/job/Platform/job/E2E/api/json"
    private val runApi = "/job/Platform/job/CI-Service-A/14/api/json"
    private val twoJobs = "jobs:\n  service-a: { path: $svc }\n  e2e: { path: $e2e }\n"

    private fun JenkinsServerBuilder.successfulRun() =
        job(svc) { run(14, result = RunStatus.SUCCESS, timestampMillis = PARENT_STARTED) }

    private fun parentJson(result: String?): String {
        val quoted = result?.let { "\"$it\"" }
        return """{"number":14,"building":${result == null},"result":$quoted,"timestamp":$PARENT_STARTED,"duration":500,"url":"https://jenkins.example.com/job/Platform/job/CI-Service-A/14/"}"""
    }

    /** E2E builds [numbers], newest first; build N started (N - [startedWithParent]) seconds after the parent. */
    private fun e2eBuilds(
        numbers: IntProgression,
        triggeredByParent: Int? = null,
        startedWithParent: Int = 0,
    ): String =
        numbers.joinToString(",", """{"name":"E2E","fullName":"$e2e","builds":[""", "]}") { n ->
            val cause = if (n == triggeredByParent) """{"upstreamProject":"$svc","upstreamBuild":14}""" else ""
            """{"number":$n,"building":false,"result":"FAILURE","timestamp":${PARENT_STARTED + (n - startedWithParent) * 1_000L},"duration":1,"actions":[{"causes":[$cause]}]}"""
        }

    @Test
    fun `an unreadable sibling job never replaces the result of the requested run`(@TempDir home: Path) {
        for (status in listOf(403, 404, 500)) {
            val caseHome = home.resolve("http-$status")
            val mock =
                givenJenkins {
                    successfulRun()
                    rawEndpoint(e2eJobApi, "nope", status = status)
                }
            val d = deps(caseHome, mock, twoJobs)
            val commands =
                listOf(
                    listOf("run", "watch", "service-a#14"),
                    listOf("run", "view", "service-a#14"),
                    listOf("run", "list", "-j", "service-a"),
                    listOf("run", "save", "service-a#14", caseHome.resolve("saved").toString()),
                )
            for (command in commands) {
                val (rc, out, err) = capture(d, *command.toTypedArray(), "--json")
                assertEquals(0, rc, "$command with HTTP $status: $err")
                assertTrue("\"service-a#14\"" in out, out)
                assertTrue("configured job 'e2e'" in err, "$command with HTTP $status must warn: $err")
            }
        }
    }

    @Test
    @Spec("CLI-02", "COMMANDS-07")
    fun `JSON payloads list the same incomplete-result warnings as stderr`(@TempDir home: Path) {
        for (status in listOf(200, 403)) {
            val caseHome = home.resolve("http-$status")
            val archive = caseHome.resolve("saved")
            val watchArchive = caseHome.resolve("watched")
            val mock =
                givenJenkins {
                    successfulRun()
                    rawEndpoint(e2eJobApi, if (status == 200) e2eBuilds(2 downTo 1) else "nope", status = status)
                }
            val d = deps(caseHome, mock, twoJobs)
            val commands =
                mapOf<List<String>, (String) -> List<String>>(
                    listOf("run", "view", "service-a#14") to { JsonCodec.decode(RunViewJson.serializer(), it).warnings },
                    listOf("run", "list", "-j", "service-a") to { JsonCodec.decode(RunListJson.serializer(), it).warnings },
                    listOf("run", "save", "service-a#14", archive.toString()) to
                        { JsonCodec.decode(RunSaveJson.serializer(), it).warnings },
                    listOf("run", "watch", "service-a#14", "--save", watchArchive.toString()) to
                        { JsonCodec.decode(RunWatchJson.serializer(), it).results.single().warnings },
                )
            for ((command, warningsIn) in commands) {
                val (rc, out, err) = capture(d, *command.toTypedArray(), "--json")
                assertEquals(0, rc, "$command: $err")
                assertTrue("\"warnings\"" in out, out)
                val warnings = warningsIn(out)
                assertEquals(if (status == 200) 0 else 1, warnings.size, "$command: $out")
                warnings.forEach { assertTrue(it in err && "configured job 'e2e'" in it, "$command: $it / $err") }
            }
            for (dir in listOf(archive, watchArchive)) {
                val saved = JsonCodec.decode(SavedRunMetadata.serializer(), dir.resolve("metadata.json").readText()).warnings
                assertEquals(if (status == 200) 0 else 1, saved.size, "$dir: $saved")
            }
        }
    }

    @Test
    @Spec("CLI-02", "COMMANDS-07", "COMMANDS-11")
    fun `scans over all configured jobs list a missing job in their JSON warnings`(@TempDir home: Path) {
        val mock =
            givenJenkins {
                successfulRun()
                rawEndpoint(e2eJobApi, "nope", status = 404)
            }
        val d = deps(home, mock, twoJobs)
        val scans =
            listOf<Triple<String, Int, (String) -> List<String>>>(
                Triple("status", 0) { JsonCodec.decode(StatusSnapshotJson.serializer(), it).warnings },
                Triple("run list --mine", 0) { JsonCodec.decode(RunListJson.serializer(), it).warnings },
                Triple("run watch", ExitCode.NOTHING_TO_WATCH.code) { JsonCodec.decode(RunWatchJson.serializer(), it).warnings },
            )
        for ((command, exit, warningsIn) in scans) {
            val (rc, out, err) = capture(d, *command.split(' ').toTypedArray(), "--json")
            assertEquals(exit, rc, "$command: $err")
            val warning = warningsIn(out).single()
            assertTrue("'e2e'" in warning && "404" in warning && warning in err, "$command: $warning")
        }

        val running =
            givenJenkins {
                job(svc) { run(14, result = RunStatus.RUNNING, user = "jdoe") }
                dynamicEndpoint(runApi) { 200 to parentJson(result = "SUCCESS") }
                rawEndpoint(e2eJobApi, "nope", status = 404)
            }
        val (rcWatch, outWatch, errWatch) = capture(deps(home.resolve("running"), running, twoJobs), "run", "watch", "--json")
        assertEquals(0, rcWatch, errWatch)
        val watched = JsonCodec.decode(RunWatchJson.serializer(), outWatch)
        assertEquals(1, watched.warnings.size, outWatch)
        assertEquals(1, watched.results.single().warnings.size, outWatch)
    }

    @Test
    @Spec("CLI-02", "COMMANDS-04")
    fun `run view reports omitted stages in JSON even when --quiet hides the stderr warning`(@TempDir home: Path) {
        val mock =
            givenJenkins {
                job(svc) { run(14, result = RunStatus.SUCCESS, timestampMillis = PARENT_STARTED) { disableWfApi() } }
            }
        val (rc, out, err) = capture(deps(home, mock), "run", "view", "service-a#14", "--json", "--quiet")
        assertEquals(0, rc, err)
        assertFalse("wfapi" in err, err)
        assertTrue("stage summary omitted" in JsonCodec.decode(RunViewJson.serializer(), out).warnings.single(), out)
    }

    @Test
    fun `rejected credentials and unreadable jobs in primary scans still fail`(@TempDir home: Path) {
        val unauthorized =
            givenJenkins {
                successfulRun()
                rawEndpoint(e2eJobApi, "nope", status = 401)
            }
        val (rcAuth, _, errAuth) = capture(deps(home.resolve("401"), unauthorized, twoJobs), "run", "view", "service-a#14")
        assertEquals(ExitCode.AUTH_FAILED.code, rcAuth, errAuth)

        val broken =
            givenJenkins {
                successfulRun()
                rawEndpoint(e2eJobApi, "nope", status = 500)
            }
        val (rcMine, _, errMine) = capture(deps(home.resolve("500"), broken, twoJobs), "run", "list", "--mine")
        assertEquals(ExitCode.RUNTIME_ERROR.code, rcMine, errMine)
    }

    @Test
    fun `run watch survives an outage in the middle of a build`(@TempDir home: Path) {
        val calls = AtomicInteger(0)
        val mock =
            givenJenkins {
                successfulRun()
                dynamicEndpoint(runApi) {
                    when (calls.incrementAndGet()) {
                        1 -> 200 to parentJson(result = null)
                        in 2..21 -> 503 to "restarting"
                        else -> 200 to parentJson(result = "SUCCESS")
                    }
                }
            }
        val (rc, _, err) = capture(deps(home, mock), "run", "watch", "service-a#14", "--interval", "20s")
        assertEquals(0, rc, err)
        assertEquals(22, calls.get())
        assertTrue("(retry 20/30)" in err, err)
    }

    @Test
    fun `run watch gives up on a lasting outage, honours --timeout, and fails fast when never reached`(@TempDir home: Path) {
        fun outageAfter(healthyPolls: Int): Pair<AtomicInteger, io.jnkscli.jenkins.fixtures.MockJenkinsServer> {
            val calls = AtomicInteger(0)
            val mock =
                givenJenkins {
                    successfulRun()
                    dynamicEndpoint(runApi) {
                        if (calls.incrementAndGet() <= healthyPolls) 200 to parentJson(result = null) else 503 to "down"
                    }
                }
            return calls to mock
        }

        val (lastingCalls, lasting) = outageAfter(healthyPolls = 1)
        val (rcLasting, _, errLasting) = capture(deps(home.resolve("a"), lasting), "run", "watch", "service-a#14")
        assertEquals(ExitCode.RUNTIME_ERROR.code, rcLasting, errLasting)
        assertEquals(1 + 30 + 1, lastingCalls.get())

        val (_, timed) = outageAfter(healthyPolls = 1)
        var clock = 0L
        val timedDeps = deps(home.resolve("b"), timed, sleep = { clock += it }, now = { clock })
        val (rcTimed, _, errTimed) = capture(timedDeps, "run", "watch", "service-a#14", "--timeout", "2m")
        assertEquals(ExitCode.WATCH_TIMEOUT.code, rcTimed, errTimed)
        assertEquals(120_000L, clock)

        val (neverCalls, never) = outageAfter(healthyPolls = 0)
        val (rcNever, _, errNever) = capture(deps(home.resolve("c"), never), "run", "watch", "service-a#14")
        assertEquals(ExitCode.RUNTIME_ERROR.code, rcNever, errNever)
        assertEquals(3, neverCalls.get())
    }

    @Test
    fun `a sign-on redirect is an error, never a console log or an archive`(@TempDir home: Path) {
        val mock =
            givenJenkins {
                successfulRun()
                redirect("/job/Platform/job/CI-Service-A/14/consoleText", "https://sso.example.com/login")
                externalUrl("https://sso.example.com/login", "<html>Sign in</html>", contentType = "text/html")
            }
        val d = deps(home, mock)
        val logFile = home.resolve("console.txt")
        val archive = home.resolve("archive")
        for (command in listOf(
            listOf("run", "log", "service-a#14"),
            listOf("run", "log", "service-a#14", "--tail", "5"),
            listOf("run", "log", "service-a#14", "-o", logFile.toString()),
            listOf("run", "save", "service-a#14", archive.toString()),
        )) {
            val (rc, _, err) = capture(d, *command.toTypedArray())
            assertEquals(ExitCode.RUNTIME_ERROR.code, rc, "$command: $err")
            assertTrue("cross-origin redirect" in err && "sign-on" in err, err)
        }
        assertFalse(logFile.exists())
        assertFalse(archive.resolve("console.txt").exists())
        assertFalse(archive.resolve("metadata.json").exists())
        assertTrue(mock.recordedRequests.none { it.url.startsWith("https://sso.example.com") })
    }

    @Test
    fun `downstream builds older than the first page are found, and an unfinished search is reported`(@TempDir home: Path) {
        fun jenkinsWith(deepPage: String) =
            AtomicInteger(0).let { calls ->
                givenJenkins {
                    successfulRun()
                    job(e2e) { run(5, result = RunStatus.FAILURE) }
                    dynamicEndpoint(e2eJobApi) {
                        200 to if (calls.incrementAndGet() % 2 == 1) e2eBuilds(40 downTo 31) else deepPage
                    }
                }
            }

        val found = deps(home.resolve("found"), jenkinsWith(e2eBuilds(40 downTo 1, triggeredByParent = 5)), twoJobs)
        val (rcView, outView, errView) = capture(found, "run", "view", "service-a#14", "--json")
        assertEquals(0, rcView, errView)
        assertEquals(listOf("e2e#5"), JsonCodec.decode(RunViewJson.serializer(), outView).downstream.map { it.runId })
        val archive = home.resolve("archive")
        val (rcSave, outSave, errSave) = capture(found, "run", "save", "service-a#14", archive.toString())
        assertEquals(0, rcSave, errSave)
        assertTrue("downstream=1" in outSave, outSave)
        assertFalse("may be missing" in errSave, errSave)

        val unfinished = deps(home.resolve("unfinished"), jenkinsWith(e2eBuilds(140 downTo 41)), twoJobs)
        val (rcWarn, _, errWarn) = capture(unfinished, "run", "view", "service-a#14")
        assertEquals(0, rcWarn, errWarn)
        assertTrue("latest 100 builds of 'e2e'" in errWarn, errWarn)
    }

    @Test
    fun `jobs whose first page reaches back past the parent are not searched again`(@TempDir home: Path) {
        val calls = AtomicInteger(0)
        val mock =
            givenJenkins {
                successfulRun()
                dynamicEndpoint(e2eJobApi) {
                    calls.incrementAndGet()
                    200 to e2eBuilds(10 downTo 1, startedWithParent = 5)
                }
            }
        val (rc, _, err) = capture(deps(home, mock, twoJobs), "run", "view", "service-a#14")
        assertEquals(0, rc, err)
        assertFalse("configured job" in err, err)
        assertEquals(1, calls.get())
    }

    private companion object {
        const val PARENT_STARTED = 1_000_000L
    }
}

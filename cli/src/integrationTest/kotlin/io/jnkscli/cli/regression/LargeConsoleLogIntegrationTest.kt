package io.jnkscli.cli.regression

import io.jnkscli.cli.CliDependencies
import io.jnkscli.cli.RunViewJson
import io.jnkscli.cli.milestone2.TriggerIntegrationHarness
import io.jnkscli.core.io.JsonCodec
import io.jnkscli.core.model.RunStatus
import io.jnkscli.core.model.Spec
import io.jnkscli.jenkins.fixtures.JenkinsServerBuilder
import io.jnkscli.jenkins.fixtures.MockJenkinsServer
import io.jnkscli.jenkins.fixtures.givenJenkins
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `run log --tail` and `run view` on console logs too large to download in reasonable time. */
@Spec("IO-01", "COMMANDS-04", "COMMANDS-05")
class LargeConsoleLogIntegrationTest : TriggerIntegrationHarness() {
    private val build = "/job/Platform/job/CI-Service-A/14"
    private val jobYaml = "jobs:\n  service-a: { path: $svc }\n"
    private val hugeLogBytes = 300L * MIB

    private fun JenkinsServerBuilder.buildWithLog(log: String) {
        job(svc) {
            run(14, result = RunStatus.SUCCESS, timestampMillis = 1_000L) { consoleText(log) }
        }
    }

    /** Answers a request for the last [maxBytes] the way Jenkins does in its multipart mode. */
    private fun JenkinsServerBuilder.logTail(
        maxBytes: Int,
        text: String,
        start: Long,
        fromNewLine: Boolean = true,
    ) {
        val newLine = if (fromNewLine) "\"startFromNewLine\":true," else ""
        rawBytesEndpoint(
            relativePath = "$build/logText/progressiveText?start=-$maxBytes",
            bytes =
                (
                    "--b1\r\nContent-Disposition: form-data;name=text\r\nContent-Type: text/plain;charset=utf-8\r\n\r\n$text" +
                        "\r\n--b1\r\nContent-Disposition: form-data;name=meta\r\nContent-Type: application/json;charset=utf-8\r\n\r\n" +
                        "{\"completed\":true,$newLine\"start\":$start,\"end\":$hugeLogBytes}\r\n--b1--"
                ).encodeToByteArray(),
            contentType = "multipart/form-data;boundary=b1;charset=utf-8",
        )
    }

    private fun MockJenkinsServer.requestsTo(endpoint: String) = recordedRequests.count { "$build/$endpoint" in it.url }

    private fun runLog(
        home: Path,
        mock: MockJenkinsServer,
        tail: Int,
    ): String {
        val out = ByteArrayOutputStream()
        val base = deps(home, mock, jobYaml)
        val withRawOut =
            CliDependencies(
                configDirProvider = base.configDirProvider,
                envProvider = base.envProvider,
                workingDirProvider = base.workingDirProvider,
                processRunner = base.processRunner,
                credentialStoreFactory = base.credentialStoreFactory,
                clientFactory = base.clientFactory,
                sleepMillis = base.sleepMillis,
                nowMillis = base.nowMillis,
                rawOut = out,
                isStdoutTty = { false },
            )
        val (rc, _, err) = capture(withRawOut, "run", "log", "service-a#14", "--tail", "$tail")
        assertEquals(0, rc, err)
        return out.toByteArray().decodeToString()
    }

    @Test
    fun `tail reads only the end of the log`(@TempDir home: Path) {
        val mock =
            givenJenkins {
                buildWithLog("must not be downloaded\n")
                logTail(256 * KIB, "one\r\ntwo zażółć\nthree\n", start = 1_000)
            }

        assertEquals("two zażółć\nthree\n", runLog(home, mock, tail = 2))
        assertEquals(0, mock.requestsTo("consoleText"))
        assertEquals("multipart/form-data", mock.recordedRequests.single { "progressiveText" in it.url }.headers["Accept"])
    }

    @Test
    fun `tail asks for a larger part when the first holds too few lines or starts mid-line`(@TempDir home: Path) {
        val mock =
            givenJenkins {
                buildWithLog("must not be downloaded\n")
                logTail(256 * KIB, "half a line\nthree\n", start = 9_000, fromNewLine = false)
                logTail(2 * MIB, "one\ntwo\nthree\n", start = 1_000)
            }

        assertEquals("two\nthree\n", runLog(home, mock, tail = 2))
        assertEquals(0, mock.requestsTo("consoleText"))
    }

    @Test
    fun `tail returns every line of a log shorter than requested`(@TempDir home: Path) {
        val mock =
            givenJenkins {
                buildWithLog("must not be downloaded\n")
                logTail(256 * KIB, "one\ntwo", start = 0, fromNewLine = false)
            }

        assertEquals("one\ntwo", runLog(home, mock, tail = 50))
        assertEquals(1, mock.requestsTo("logText"))
    }

    @Test
    fun `tail falls back to the whole log when Jenkins ignores or rejects the request`(@TempDir home: Path) {
        val log = "one\ntwo\nthree\n"
        val ignoring =
            givenJenkins {
                buildWithLog(log)
                rawEndpoint("$build/logText/progressiveText", "wrong part of the log\n", contentType = "text/plain")
            }
        val rejecting =
            givenJenkins {
                buildWithLog(log)
                rawEndpoint("$build/logText/progressiveText", "past the end of the log", status = 500)
            }

        assertEquals("two\nthree\n", runLog(home.resolve("a"), ignoring, tail = 2))
        assertEquals("two\nthree\n", runLog(home.resolve("b"), rejecting, tail = 2))
    }

    @Test
    fun `view skips node waits of an oversized log without downloading it`(@TempDir home: Path) {
        val mock =
            givenJenkins {
                buildWithLog("must not be downloaded\n")
                logTail(1, "\n", start = hugeLogBytes - 1, fromNewLine = false)
            }

        val (rc, out, err) = capture(deps(home, mock, jobYaml), "run", "view", "service-a#14", "--json")

        val expected = "Warning: console log is 300 MiB, over the 16 MiB limit; node wait times omitted."
        val view = JsonCodec.decode(RunViewJson.serializer(), out)
        assertEquals(0, rc, err)
        assertTrue(expected in err, err)
        assertTrue(expected in view.warnings, out)
        assertEquals(null, view.totalNodeWaitMillis)
        assertEquals(RunStatus.SUCCESS, view.status)
        assertEquals(0, mock.requestsTo("consoleText"))
    }

    @Test
    fun `view stops downloading an oversized log when Jenkins does not report its size`(@TempDir home: Path) {
        val mock = givenJenkins { buildWithLog("x".repeat(16 * MIB + 1)) }

        val (rc, out, err) = capture(deps(home, mock, jobYaml), "run", "view", "service-a#14")

        assertEquals(0, rc, err)
        assertTrue("console log is over the 16 MiB limit; node wait times omitted." in err, err)
        assertFalse("NodeWait" in out, out)
        assertEquals(0, mock.requestsTo("timestamps"))
    }

    private companion object {
        const val KIB = 1024
        const val MIB = 1024 * KIB
    }
}

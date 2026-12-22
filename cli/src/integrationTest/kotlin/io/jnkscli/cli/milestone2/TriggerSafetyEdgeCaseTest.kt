package io.jnkscli.cli.milestone2

import io.jnkscli.cli.*

import io.jnkscli.core.io.AtomicFileWriter
import io.jnkscli.core.io.JsonCodec
import io.jnkscli.core.model.Credential
import io.jnkscli.core.model.DesktopNotifier
import io.jnkscli.core.model.Origin
import io.jnkscli.core.model.ProcessResult
import io.jnkscli.core.model.ProcessRunner
import io.jnkscli.core.model.Spec
import io.jnkscli.jenkins.JenkinsClient
import io.jnkscli.jenkins.fixtures.MockJenkinsServer
import io.jnkscli.jenkins.fixtures.givenJenkins
import io.jnkscli.os.FileCredentialStore
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Shared harness of the round-2 verifier tests (also used by `M2R2VerifierProbesTest`). */
abstract class TriggerIntegrationHarness {
    protected val svc = "Platform/CI-Service-A"
    protected val noGit =
        object : ProcessRunner {
            override fun run(
                command: List<String>,
                workingDir: String?,
                timeoutMillis: Long,
            ) = ProcessResult(128, "", "")
        }

    protected fun deps(
        home: Path,
        mock: MockJenkinsServer,
        profileBody: String = "jobs:\n  service-a: { path: $svc }\n",
        sleep: suspend (Long) -> Unit = {},
        now: () -> Long = { System.currentTimeMillis() },
        notifier: () -> DesktopNotifier = { error("unexpected desktop notification") },
    ): CliDependencies {
        val dir = home.resolve(".config/jnks")
        val creds = dir.resolve("credentials.yaml")
        AtomicFileWriter.writeUtf8(dir.resolve("config.yaml"), "default_profile: work\nprotected_branches: [main]\n")
        AtomicFileWriter.writeUtf8(dir.resolve("profiles/work.yaml"), "url: ${mock.baseUrl}\nuser: jdoe\n$profileBody")
        FileCredentialStore(creds, homeDir = home).save("work", Credential(Origin.parse(mock.baseUrl), "tok"))
        return CliDependencies(
            configDirProvider = { dir },
            envProvider = { emptyMap() },
            workingDirProvider = { home },
            processRunner = noGit,
            credentialStoreFactory = { FileCredentialStore(creds, homeDir = home) },
            clientFactory = { JenkinsClient(it, engine = mock.engine) },
            sleepMillis = sleep,
            nowMillis = now,
            isStdoutTty = { false },
            lineReader = { null },
            desktopNotifierFactory = notifier,
        )
    }

    protected fun capture(
        deps: CliDependencies,
        vararg args: String,
    ): Triple<Int, String, String> {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val so = System.out
        val se = System.err
        System.setOut(PrintStream(out, true))
        System.setErr(PrintStream(err, true))
        val rc =
            try {
                executeWithExitTrap(JnksCommand(deps), arrayOf(*args))
            } finally {
                System.setOut(so)
                System.setErr(se)
            }
        return Triple(rc, out.toString(), err.toString())
    }

    protected fun posts(mock: MockJenkinsServer) = mock.recordedRequests.filter { it.method == "POST" }.map { it.url }

    protected fun location(url: String) = mapOf("Location" to url)
}

/** Graduated round-2 verifier regression tests (`M2R-1a`, `M2R-1b`, `M2R-2`, `M2R-3`). */
@Spec("TRIGGER-05", "TRIGGER-06", "TRIGGER-07", "CONFIG-06", "CLI-02")
class TriggerSafetyEdgeCaseTest : TriggerIntegrationHarness() {
    // ---------------------------------------------------------------------------------------------------------
    // M2R-1: unlisted multibranch child & multibranch/folder container refusal.
    // ---------------------------------------------------------------------------------------------------------

    @Test
    @Spec("TRIGGER-06", "TRIGGER-07", "CONFIG-06")
    fun `M2R-1a unlisted multibranch child typed as a job path is still checked against protected_branches`(
        @TempDir home: Path,
    ) {
        val mock = givenJenkins { job("Platform/Other-MB") { child("main") { branchHead() } } }
        val d = deps(home, mock, "allow_unlisted_jobs: true\njobs:\n  service-a: { path: $svc }\n")
        val control = capture(d, "run", "start", "-j", "Platform/Other-MB", "-b", "main", "--queue-timeout", "0s")
        assertEquals(13, control.first, "control: `-b main` on the same unlisted multibranch is refused")
        val (rc, out, _) = capture(d, "run", "start", "-j", "Platform/Other-MB/main", "--queue-timeout", "0s")
        assertEquals(emptyList(), posts(mock), "protected `main` was triggered through the job-path shape: $out")
        assertEquals(13, rc)
    }

    @Test
    @Spec("TRIGGER-07")
    fun `M2R-1b folder plus multibranch name never POSTs build to the multibranch project itself`(
        @TempDir home: Path,
    ) {
        val mock =
            givenJenkins {
                job(svc) { child("main") { branchHead() } }
                // `Platform` is a plain folder that contains the configured multibranch project.
                rawEndpoint(
                    "/job/Platform/api/json",
                    """{"_class":"com.cloudbees.hudson.plugins.folder.Folder","name":"Platform","fullName":"Platform",""" +
                        """"jobs":[{"_class":"org.jenkinsci.plugins.workflow.multibranch.WorkflowMultiBranchProject",""" +
                        """"name":"CI-Service-A","fullName":"$svc"}]}""",
                )
            }
        val d = deps(home, mock, "allow_unlisted_jobs: true\njobs:\n  service-a: { path: $svc }\n")
        val (rc, out, err) = capture(d, "run", "start", "-j", "Platform", "-b", "CI-Service-A", "--queue-timeout", "0s")
        // Live 2.580.3: this POST starts a branch scan ("Started by user jdoe / Starting branch indexing") and answers 302.
        assertEquals(emptyList(), posts(mock), "a write was sent to the multibranch project itself (rc=$rc out=$out err=$err)")
        assertEquals(10, rc)
    }

    // ---------------------------------------------------------------------------------------------------------
    // M2R-2: trigger accepted (201/303) but the Location is refused -> exit 15, stderr warns, JSON includes queue_id or null.
    // ---------------------------------------------------------------------------------------------------------

    @Test
    @Spec("TRIGGER-05", "CLI-02")
    fun `M2R-2 accepted trigger with a refused Location still says on stderr and stdout that a build was triggered`(
        @TempDir home: Path,
    ) {
        // A TLS-terminating proxy that does not forward the scheme makes Jenkins answer with an http:// Location.
        for (loc in listOf("http://jenkins.example.com/queue/item/41/", "https://jenkins.internal.example.com/queue/item/41/")) {
            val mock =
                givenJenkins {
                    job(svc) { child("dev") {} }
                    rawEndpoint("/job/Platform/job/CI-Service-A/job/dev/build", "", status = 201, extraHeaders = location(loc))
                }
            val (rc, out, err) = capture(deps(home, mock), "run", "start", "service-a:dev", "--json")
            assertEquals(15, rc, "Location=$loc must exit 15")
            assertEquals(1, posts(mock).size)
            assertEquals(0, mock.recordedRequests.count { "/queue/" in it.url }, "Location=$loc must never be requested")
            assertTrue(
                "trigger" in err.lowercase() && ("accepted" in err.lowercase() || "already triggered" in err.lowercase()),
                "Location=$loc rc=$rc: stderr does not say that Jenkins accepted the trigger: '$err'",
            )
            assertTrue(out.isNotBlank(), "Location=$loc rc=$rc: --json stdout is empty although HTTP 201 was received")
            val decoded = JsonCodec.decode(RunStartJson.serializer(), out)
            assertEquals(41L, decoded.queueId, "Location=$loc should report extracted queue_id=41")
            assertEquals("service-a:dev#q41", decoded.runId)
            assertNotNull(decoded.error)
        }

        // Unparseable / non-queue refused Location emits queue_id=null + error and exits 15 without requesting Location.
        val badPathMock =
            givenJenkins {
                job(svc) { child("dev") {} }
                rawEndpoint(
                    "/job/Platform/job/CI-Service-A/job/dev/build",
                    "",
                    status = 201,
                    extraHeaders = location("https://evil.example.com/not-a-queue/"),
                )
            }
        val (badRc, badOut, badErr) = capture(deps(home, badPathMock), "run", "start", "service-a:dev", "--json")
        assertEquals(15, badRc)
        assertTrue("accepted" in badErr.lowercase(), "stderr='$badErr'")
        val badDecoded = JsonCodec.decode(RunStartJson.serializer(), badOut)
        assertNull(badDecoded.queueId)
        assertNotNull(badDecoded.error)

        // Credentials embedded in a refused Location header must never leak into stderr or JSON error.
        val credsLocMock =
            givenJenkins {
                job(svc) { child("dev") {} }
                rawEndpoint(
                    "/job/Platform/job/CI-Service-A/job/dev/build",
                    "",
                    status = 201,
                    extraHeaders = location("https://alice:top-secret-pw@evil.example.com/queue/item/41/"),
                )
            }
        val (credRc, credOut, credErr) = capture(deps(home, credsLocMock), "run", "start", "service-a:dev", "--json")
        assertEquals(15, credRc)
        assertTrue("top-secret-pw" !in credErr, "Secret leaked to stderr: $credErr")
        assertTrue("top-secret-pw" !in credOut, "Secret leaked to stdout: $credOut")
    }

    @Test
    @Spec("TRIGGER-06", "TRIGGER-07")
    fun `listed branch child never doubles POST path and triggerable false on child is never shadowed by parent`(
        @TempDir home: Path,
    ) {
        val mock =
            givenJenkins {
                job("Platform/Other-MB") { child("dev") { branchHead() } }
                triggerReturnsQueueId("Platform/Other-MB", 905L, child = "dev")
            }
        // Child listed without parent: `-j Platform/Other-MB -b dev` must POST once to `/job/Platform/job/Other-MB/job/dev/build`.
        val childOnly = deps(home, mock, "allow_unlisted_jobs: true\njobs:\n  mb-dev: { path: Platform/Other-MB/dev }\n")
        val (rc, out, err) = capture(childOnly, "run", "start", "-j", "Platform/Other-MB", "-b", "dev", "--queue-timeout", "0s", "--json")
        assertEquals(0, rc, "stderr=$err")
        assertEquals(listOf("https://jenkins.example.com/job/Platform/job/Other-MB/job/dev/build"), posts(mock))
        assertTrue("905" in out, out)

        // Parent triggerable:true + child triggerable:false must still refuse with exit 13 and zero POSTs.
        val mock2 = givenJenkins { job("Platform/Other-MB") { child("dev") { branchHead() } } }
        val shadowed =
            deps(
                home,
                mock2,
                "allow_unlisted_jobs: true\njobs:\n  mb: { path: Platform/Other-MB, triggerable: true }\n  mb-dev: { path: Platform/Other-MB/dev, triggerable: false }\n",
            )
        val (rc2, _, _) = capture(shadowed, "run", "start", "-j", "Platform/Other-MB", "-b", "dev", "--queue-timeout", "0s")
        assertEquals(13, rc2)
        assertEquals(emptyList(), posts(mock2))
    }

    // ---------------------------------------------------------------------------------------------------------
    // M2R-3: queue id is printed to stderr immediately after acceptance, BEFORE the first wait.
    // ---------------------------------------------------------------------------------------------------------

    @Test
    @Spec("TRIGGER-05", "CLI-02")
    fun `M2R-3 queue id is already on stderr when run start first blocks waiting`(
        @TempDir home: Path,
    ) {
        for (mode in listOf(emptyList(), listOf("--json"), listOf("--json", "--watch"), listOf("-q", "--watch"))) {
            val mock =
                givenJenkins {
                    triggerReturnsQueueId(svc, 801L, child = "dev")
                    queueItem(801L, svc, child = "dev") // stays queued
                    job(svc) { child("dev") {} }
                }
            val err = ByteArrayOutputStream()
            val se = System.err
            val so = System.out
            var clock = 0L
            var stderrAtFirstWait: String? = null
            val d =
                deps(
                    home,
                    mock,
                    sleep = { ms ->
                        if (stderrAtFirstWait == null) stderrAtFirstWait = err.toString()
                        clock += ms
                    },
                    now = { clock },
                )
            System.setErr(PrintStream(err, true))
            System.setOut(PrintStream(ByteArrayOutputStream(), true))
            try {
                executeWithExitTrap(JnksCommand(d), arrayOf("run", "start", "service-a:dev", "--timeout", "40s", *mode.toTypedArray()))
            } finally {
                System.setErr(se)
                System.setOut(so)
            }
            assertEquals(1, posts(mock).size, "$mode")
            assertTrue(
                "q801" in stderrAtFirstWait.orEmpty(),
                "$mode: a kill at the first wait leaves no trace of the triggered build; stderr so far: '$stderrAtFirstWait'",
            )
        }
    }
}

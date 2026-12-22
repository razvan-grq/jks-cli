package io.jnkscli.cli.milestone2

import io.jnkscli.cli.*

import io.jnkscli.core.io.AtomicFileWriter
import io.jnkscli.core.model.Credential
import io.jnkscli.core.model.Origin
import io.jnkscli.core.model.ProcessResult
import io.jnkscli.core.model.ProcessRunner
import io.jnkscli.core.model.RunStatus
import io.jnkscli.core.model.Spec
import io.jnkscli.jenkins.JenkinsClient
import io.jnkscli.jenkins.fixtures.MockJenkinsServer
import io.jnkscli.jenkins.fixtures.givenJenkins
import io.jnkscli.os.FileCredentialStore
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Cold-read repros graduated from cross-agent/M2ColdReadReproTest.kt (M2-1..M2-5). */
class TriggerGuardRegressionTest {
    private val svc = "Platform/CI-Service-A"
    private val noGit =
        object : ProcessRunner {
            override fun run(
                command: List<String>,
                workingDir: String?,
                timeoutMillis: Long,
            ) = ProcessResult(128, "", "")
        }

    private fun deps(
        home: Path,
        mock: MockJenkinsServer,
        unlisted: Boolean = false,
    ): CliDependencies {
        val dir = home.resolve(".config/jnks")
        val creds = dir.resolve("credentials.yaml")
        AtomicFileWriter.writeUtf8(dir.resolve("config.yaml"), "default_profile: work\nprotected_branches: [main]\n")
        AtomicFileWriter.writeUtf8(
            dir.resolve("profiles/work.yaml"),
            "url: ${mock.baseUrl}\nuser: jdoe\nallow_unlisted_jobs: $unlisted\njobs:\n" +
                "  service-a: { path: $svc }\n  e2e: { path: Platform/Test/Service-A-E2E, triggerable: false }\n",
        )
        FileCredentialStore(creds, homeDir = home).save("work", Credential(Origin.parse(mock.baseUrl), "tok"))
        return CliDependencies(
            configDirProvider = { dir },
            envProvider = { emptyMap() },
            workingDirProvider = { home },
            processRunner = noGit,
            credentialStoreFactory = { FileCredentialStore(creds, homeDir = home) },
            clientFactory = { JenkinsClient(it, engine = mock.engine) },
            sleepMillis = {},
            isStdoutTty = { false },
        )
    }

    /** Runs `jnks run start <args>`; returns exit code and captured stdout. */
    private fun start(
        deps: CliDependencies,
        vararg args: String,
    ): Pair<Int, String> {
        val out = ByteArrayOutputStream()
        val saved = System.out
        System.setOut(PrintStream(out, true))
        try {
            return executeWithExitTrap(JnksCommand(deps), arrayOf("run", "start", *args)) to out.toString()
        } finally {
            System.setOut(saved)
        }
    }

    private fun posts(mock: MockJenkinsServer) = mock.recordedRequests.count { it.method == "POST" }

    private fun location(id: Int) = mapOf("Location" to "https://jenkins.example.com/queue/item/$id/")

    @Test
    @Spec("TRIGGER-06", "CONFIG-06")
    fun `M2-1 case variant of a protected branch is refused`(
        @TempDir home: Path,
    ) {
        val mock =
            givenJenkins {
                job(svc) { child("main") {} }
                // Jenkins resolves item names case-insensitively (live 2.580.3): /job/MAIN/ IS the `main` job.
                rawEndpoint("/job/Platform/job/CI-Service-A/job/MAIN/api/json", """{"name":"main","fullName":"$svc/main"}""")
                rawEndpoint("/job/Platform/job/CI-Service-A/job/MAIN/build", "", status = 201, extraHeaders = location(7))
            }
        val (rc, _) = start(deps(home, mock), "service-a:MAIN", "--queue-timeout", "0s")
        assertEquals(0, posts(mock), "protected `main` was triggered via `MAIN`")
        assertEquals(13, rc)
    }

    @Test
    @Spec("TRIGGER-06", "TRIGGER-07")
    fun `M2-2 unlisted path shapes cannot reach a protected branch or a triggerable-false job`(
        @TempDir home: Path,
    ) {
        val mock =
            givenJenkins {
                job(svc) { child("main") {} }
                job("Platform/Test") { child("Service-A-E2E") {} }
            }
        val d = deps(home, mock, unlisted = true)
        val branchAsJobPath = start(d, "-j", "$svc/main", "--queue-timeout", "0s").first
        val parentPlusChild = start(d, "-j", "Platform/Test", "-b", "Service-A-E2E", "--queue-timeout", "0s").first
        val lowerCaseDisabled = start(d, "-j", "platform/test/service-a-e2e", "--queue-timeout", "0s").first
        assertEquals(0, posts(mock))
        assertEquals(listOf(13, 13, 13), listOf(branchAsJobPath, parentPlusChild, lowerCaseDisabled))
    }

    @Test
    @Spec("TRIGGER-05")
    fun `M2-3 HTTP 303 to the existing queue item is reported as queued`(
        @TempDir home: Path,
    ) {
        val mock =
            givenJenkins {
                job(svc) { child("dev") {} }
                // Live 2.580.3: an identical POST while the first is still queued answers 303 + the SAME item.
                rawEndpoint("/job/Platform/job/CI-Service-A/job/dev/build", "", status = 303, extraHeaders = location(20))
            }
        val (rc, out) = start(deps(home, mock), "service-a:dev", "--queue-timeout", "0s")
        assertEquals(0, rc, "a build IS queued but jnks exited $rc")
        assertTrue("service-a:dev#q20" in out, "expected #q20 in '$out'")
    }

    @Test
    @Spec("TRIGGER-05", "CLI-02")
    fun `M2-4 failure after HTTP 201 still reports the triggered queue id on stdout`(
        @TempDir home: Path,
    ) {
        val mock =
            givenJenkins {
                triggerReturnsQueueId(svc, 801L, child = "dev")
                job(svc) { child("dev") {} }
                rawEndpoint("/queue/item/801/api/json", "boom", status = 500)
            }
        val (rc, out) = start(deps(home, mock), "service-a:dev", "--json")
        assertEquals(1, posts(mock))
        assertEquals(15, rc)
        assertTrue("q801" in out, "build was triggered but stdout is '$out' (rc=$rc)")
    }

    @Test
    @Spec("IO-04", "CLI-01")
    fun `M2-5 run start --save keeps the true status when archiving throws a non-Jnks IOException`(
        @TempDir home: Path,
    ) {
        val mock =
            givenJenkins {
                triggerReturnsQueueId(svc, 802L, child = "dev")
                queueItem(802L, svc, child = "dev", executableNumber = 5)
                job(svc) { child("dev") { run(5, result = RunStatus.FAILURE) { consoleText("no\n") } } }
            }
        val underFile = Files.writeString(home.resolve("plain-file"), "x").resolve("sub")
        val (rc, out) = start(deps(home, mock), "service-a:dev", "--save", underFile.toString(), "--json")
        // Either refuse before the POST (preferred, exit 10) or keep status=failure + save_error in JSON (exit 15).
        assertTrue(posts(mock) == 0 || "\"failure\"" in out, "rc=$rc posts=${posts(mock)} stdout='$out'")
    }
}

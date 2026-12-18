package io.jkscli.cli.milestone2

import io.jkscli.cli.*

import io.jkscli.core.io.AtomicFileWriter
import io.jkscli.core.model.Credential
import io.jkscli.core.model.Origin
import io.jkscli.core.model.ProcessResult
import io.jkscli.core.model.ProcessRunner
import io.jkscli.core.model.RunStatus
import io.jkscli.core.model.Spec
import io.jkscli.jenkins.JenkinsClient
import io.jkscli.jenkins.fixtures.MockJenkinsServer
import io.jkscli.jenkins.fixtures.givenJenkins
import io.jkscli.os.FileCredentialStore
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Cold-read claim assertions graduated from cross-agent/M2ColdReadClaimChecksTest.kt. */
class TriggerContractVerificationTest {
    private fun gitOn(branch: String?) =
        object : ProcessRunner {
            override fun run(
                command: List<String>,
                workingDir: String?,
                timeoutMillis: Long,
            ): ProcessResult =
                when {
                    branch == null -> ProcessResult(128, "", "no git")
                    command.contains("--is-inside-work-tree") -> ProcessResult(0, "true\n", "")
                    command.contains("remote") && !command.contains("get-url") -> ProcessResult(0, "origin\n", "")
                    command.contains("get-url") -> ProcessResult(0, "git@github.com:org/service-a.git\n", "")
                    command.contains("--show-current") -> ProcessResult(0, "$branch\n", "")
                    command.contains("@{u}") -> ProcessResult(0, "origin/$branch\n", "")
                    else -> ProcessResult(1, "", "unsupported")
                }
        }

    private fun deps(
        home: Path,
        mock: MockJenkinsServer,
        branch: String? = null,
    ): CliDependencies {
        val dir = home.resolve(".config/jks")
        val creds = dir.resolve("credentials.yaml")
        AtomicFileWriter.writeUtf8(dir.resolve("config.yaml"), "default_profile: work\nprotected_branches: [main]\n")
        AtomicFileWriter.writeUtf8(
            dir.resolve("profiles/work.yaml"),
            "url: ${mock.baseUrl}\nuser: jdoe\njobs:\n  service-a: { path: Platform/CI-Service-A, repo_match: \"*/service-a\" }\n",
        )
        FileCredentialStore(creds, homeDir = home).save("work", Credential(Origin.parse(mock.baseUrl), "tok"))
        return CliDependencies(
            configDirProvider = { dir },
            envProvider = { emptyMap() },
            workingDirProvider = { home },
            processRunner = gitOn(branch),
            credentialStoreFactory = { FileCredentialStore(creds, homeDir = home) },
            clientFactory = { JenkinsClient(it, engine = mock.engine) },
            sleepMillis = {},
            isStdoutTty = { false },
            lineReader = { null },
        )
    }

    private fun capture(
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
                executeWithExitTrap(JksCommand(deps), arrayOf(*args))
            } finally {
                System.setOut(so)
                System.setErr(se)
            }
        return Triple(rc, out.toString(), err.toString())
    }

    @Test
    @Spec("NAMING-01", "CONFIG-02")
    fun `E2-H1 profile prefix conflicts with -P placed after the subcommand`(
        @TempDir home: Path,
    ) {
        val mock = givenJenkins { job("Platform/CI-Service-A") { child("feature/x") {} } }
        val (rc, _, _) = capture(deps(home, mock), "run", "start", "work@service-a:feature/x", "-P", "other", "--dry-run")
        assertEquals(10, rc)
    }

    @Test
    @Spec("IO-04", "CLI-01")
    fun `E2-H3 run start --save IO failure keeps true status in JSON or refuses pre-POST`(
        @TempDir home: Path,
    ) {
        val mock =
            givenJenkins {
                triggerReturnsQueueId("Platform/CI-Service-A", 802L, child = "feature/x")
                queueItem(802L, "Platform/CI-Service-A", child = "feature/x", executableNumber = 5)
                job("Platform/CI-Service-A") {
                    child("feature/x") { run(5, result = RunStatus.FAILURE) { consoleText("no\n") } }
                }
            }
        val file = Files.writeString(home.resolve("plain-file"), "x")
        val (rc, out, _) =
            capture(deps(home, mock), "run", "start", "service-a:feature/x", "--save", file.resolve("sub").toString(), "--json")
        val posts = mock.recordedRequests.count { it.method == "POST" }
        assertTrue(
            (posts == 0 && rc == 10) || (rc == 15 && "\"failure\"" in out.lowercase()),
            "Expected pre-POST exit 10 or post-save exit 15 with true status FAILURE, got rc=$rc posts=$posts out='$out'",
        )
    }

    private fun prParent(originClass: String?): String {
        val origin = if (originClass != null) ""","origin":{"_class":"$originClass"}""" else ""
        fun childJson(
            name: String,
            head: String,
        ) = """{"_class":"org.jenkinsci.plugins.workflow.job.WorkflowJob","name":"$name","property":[{"_class":"org.jenkinsci.plugins.workflow.multibranch.BranchJobProperty","branch":{"head":$head}}]}"""
        val pr = childJson("PR-77", """{"_class":"org.jenkinsci.plugins.github_branch_source.PullRequestSCMHead","id":"77","sourceBranch":"feature/x","target":{"name":"main"}$origin}""")
        val br = childJson("feature%2Fx", """{"_class":"jenkins.plugins.git.GitBranchSCMHead"}""")
        return """{"_class":"org.jenkinsci.plugins.workflow.multibranch.WorkflowMultiBranchProject","name":"CI-Service-A","jobs":[$pr,$br]}"""
    }

    private fun forkScenario(
        home: Path,
        originClass: String?,
    ): String {
        val mock =
            givenJenkins {
                job("Platform/CI-Service-A") {
                    child("feature/x") {}
                    child("PR-77") { changeRequest(id = "77", sourceBranch = "feature/x", originClass = originClass) }
                }
                rawEndpoint("/job/Platform/job/CI-Service-A/api/json", prParent(originClass))
            }
        val (_, out, _) = capture(deps(home, mock, branch = "feature/x"), "run", "start", "--dry-run", "-q")
        return out.trim()
    }

    @Test
    @Spec("TRIGGER-04")
    fun `E1-H5 fork PR and PR head with missing origin both fail closed and are not auto-targeted`(
        @TempDir home: Path,
    ) {
        assertEquals("service-a:feature/x", forkScenario(home, "jenkins.scm.api.SCMHeadOrigin\$Fork"))
        assertEquals("service-a:feature/x", forkScenario(home, null))
        assertEquals("service-a:PR-77", forkScenario(home, "jenkins.scm.api.SCMHeadOrigin\$Default"))
    }

    @Test
    @Spec("TRIGGER-06", "TRIGGER-07")
    fun `E1-H1 password value never reaches stdout or stderr`(
        @TempDir home: Path,
    ) {
        val mock =
            givenJenkins {
                triggerReturnsQueueId("Platform/CI-Service-A", 803L, child = "feature/x")
                job("Platform/CI-Service-A") {
                    child("feature/x") {
                        param("SECRET", type = "PasswordParameterDefinition", isPassword = true)
                        param("ENV", choices = listOf("A", "B"), default = "A")
                    }
                }
            }
        val d = deps(home, mock)
        val all = StringBuilder()
        for (extra in listOf(listOf("--dry-run", "--json"), listOf("--dry-run"), listOf("-p", "ENV=Z"), listOf("--queue-timeout", "0s", "--json"))) {
            val (_, out, err) = capture(d, "run", "start", "service-a:feature/x", "-p", "SECRET=hunter2", *extra.toTypedArray())
            all.append(out).append(err)
        }
        val (_, o2, e2) = capture(d, "run", "start", "service-a:feature/x", "-p", "SECRET:hunter2")
        assertFalse("hunter2" in all.toString(), all.toString())
        assertTrue(mock.recordedRequests.any { it.method == "POST" && it.body?.contains("SECRET=hunter2") == true })
        assertFalse("hunter2" in o2 + e2, "malformed -p echoes the secret: $e2")
    }

    @Test
    @Spec("TRIGGER-06", "AUTH-03")
    fun `E1-H4 MR with unknown source is refused through the CLI and E1-H2 crumb fetch never leaves origin`(
        @TempDir home: Path,
    ) {
        val mock =
            givenJenkins {
                requireCrumb()
                job("Platform/CI-Service-A") {
                    child("MR-99") { changeRequest(id = "99", provider = "unknown") }
                    child("feature/x") {}
                }
                redirect("/crumbIssuer/api/json", "https://evil.example.com/crumb")
                externalUrl("https://evil.example.com/crumb", """{"crumbRequestField":"Jenkins-Crumb","crumb":"mock-crumb-123"}""")
            }
        val d = deps(home, mock)
        val (rcMr, _, _) = capture(d, "run", "start", "service-a:MR-99")
        assertEquals(13, rcMr)
        val (rcCrumb, _, _) = capture(d, "run", "start", "service-a:feature/x", "--queue-timeout", "0s")
        assertEquals(0, mock.recordedRequests.count { "evil" in it.url })
        assertTrue(rcCrumb != 0)
    }
}

package io.jnkscli.cli.milestone2

import io.jnkscli.cli.*
import io.jnkscli.core.io.JsonCodec
import io.jnkscli.core.model.RunStatus
import io.jnkscli.core.model.Spec
import io.jnkscli.jenkins.fixtures.givenJenkins
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Integration tests covering review-hardening security fixes, correctness invariants, and CLI edge cases.
 */
@Spec("TRIGGER-06", "TRIGGER-07", "COMMANDS-02", "COMMANDS-03", "COMMANDS-04", "COMMANDS-06", "COMMANDS-08", "API-01", "AUTH-02", "CLI-03", "CLI-04")
class ReviewHardeningIntegrationTest : TriggerIntegrationHarness() {
    @Test
    fun `configured folder never grants triggerability to unlisted children and child SafetyPolicy tightens parent`(@TempDir home: Path) {
        val mock =
            givenJenkins {
                rawEndpoint(
                    "/job/Prod/api/json",
                    """{"_class":"com.cloudbees.hudson.plugins.folder.Folder","name":"Prod","fullName":"Prod",""" +
                        """"jobs":[{"_class":"org.jenkinsci.plugins.workflow.job.WorkflowJob","name":"SecretDeploy","fullName":"Prod/SecretDeploy"}]}""",
                )
                job("Prod/SecretDeploy") {
                    param("ENV", default = "prod")
                }
                job("Platform/CI-Service-A") {
                    child("dev") {
                        branchHead()
                        param("DEPLOY", default = "true")
                    }
                }
            }
        val profileYaml =
            """
            allow_unlisted_jobs: false
            jobs:
              prod-folder:
                path: Prod
                triggerable: true
              service-a:
                path: Platform/CI-Service-A
                triggerable: true
              service-a-dev:
                path: Platform/CI-Service-A/dev
                triggerable: true
                protected_params:
                  DEPLOY:
                    safe_values: ["false"]
            """.trimIndent() + "\n"
        val d = deps(home, mock, profileYaml)

        // Folder + `-b SecretDeploy` must fail closed (unlisted job, exit 13, 0 POSTs).
        val (rc1, _, _) = capture(d, "run", "start", "-j", "prod-folder", "-b", "SecretDeploy", "--queue-timeout", "0s")
        assertEquals(13, rc1)

        // Direct path `Prod/SecretDeploy` inside configured folder must also fail closed (exit 13, 0 POSTs).
        val (rc2, _, _) = capture(d, "run", "start", "-j", "Prod/SecretDeploy", "--queue-timeout", "0s")
        assertEquals(13, rc2)

        // Stricter child SafetyPolicy (`DEPLOY` safe_values=["false"]) must merge with parent and block `DEPLOY=true`.
        val (rc3, _, err3) = capture(d, "run", "start", "service-a:dev", "-p", "DEPLOY=true", "--queue-timeout", "0s")
        assertEquals(13, rc3, err3)
        assertEquals(emptyList(), posts(mock))
    }

    @Test
    fun `run params rejects queue item belonging to a different job`(@TempDir home: Path) {
        val mock =
            givenJenkins {
                queueItem(77L, "Platform/Other-Job")
            }
        val (rc, _, err) = capture(deps(home, mock), "run", "params", "service-a#q77", "--json")
        assertEquals(10, rc)
        assertTrue("not requested job" in err.lowercase(), err)
    }

    @Test
    fun `api rejects malformed percent-encoding masking traversal and HTTPS profile refuses HTTP loopback downgrade`(@TempDir home: Path) {
        val mock =
            givenJenkins {
                redirect("/whoAmI/api/json", "http://127.0.0.1:18080/whoAmI/api/json")
            }
        val d = deps(home, mock, "allow_insecure_localhost: true\njobs:\n  service-a: { path: $svc }\n")

        val (rcBadPct, _, _) = capture(d, "api", "/job/Platform/job/CI-Service-A/..%2F..%2Fbuild%ZZ/api/json")
        assertEquals(10, rcBadPct)

        val (rcDoublePct, _, _) = capture(d, "api", "/job/Platform/job/CI-Service-A/..%252F..%252F%ZZ/api/json")
        assertEquals(10, rcDoublePct)

        val (rcDowngrade, _, errDowngrade) = capture(d, "auth", "status")
        assertEquals(11, rcDowngrade, errDowngrade)
        assertTrue("downgrade" in errDowngrade.lowercase(), errDowngrade)
    }

    @Test
    fun `run list filters fork PRs, supports --all --mine --status --limit, and links 3-hop downstream chains`(@TempDir home: Path) {
        val mock =
            givenJenkins {
                whoAmI("jdoe", authenticated = true)
                job(svc) {
                    child("feature/x") {
                        run(10, result = RunStatus.SUCCESS, user = "jdoe", timestampMillis = 1_000L)
                    }
                    child("PR-99") {
                        changeRequest(
                            id = "99",
                            sourceBranch = "feature/x",
                            originClass = "jenkins.scm.api.SCMHeadOrigin\$Fork",
                        )
                        run(5, result = RunStatus.FAILURE, user = "other", timestampMillis = 2_000L)
                    }
                }
                job("Platform/Mid") {
                    run(
                        20,
                        result = RunStatus.SUCCESS,
                        user = null,
                        timestampMillis = 3_000L,
                        upstreamProject = "$svc/feature/x",
                        upstreamBuild = 10,
                    )
                }
                job("Platform/Leaf") {
                    run(
                        30,
                        result = RunStatus.FAILURE,
                        user = null,
                        timestampMillis = 4_000L,
                        upstreamProject = "Platform/Mid",
                        upstreamBuild = 20,
                    )
                }
            }
        val profileYaml =
            """
            jobs:
              service-a: { path: $svc }
              mid: { path: Platform/Mid }
              leaf: { path: Platform/Leaf }
            """.trimIndent() + "\n"
        val d = deps(home, mock, profileYaml)

        // Fork PR-99 must NOT be included when listing branch `feature/x`.
        val (rcBranch, outBranch, errBranch) = capture(d, "run", "list", "-j", "service-a", "-b", "feature/x", "--json")
        assertEquals(0, rcBranch, errBranch)
        val branchRuns = JsonCodec.decode(RunListJson.serializer(), outBranch).runs
        assertEquals(listOf("service-a:feature/x#10"), branchRuns.map { it.runId })

        // `--mine` discovers 3-hop transitive chain A -> B -> C; combining `--mine --all` exits 10.
        val (rcCombo, _, _) = capture(d, "run", "list", "--mine", "--all", "--json")
        assertEquals(10, rcCombo)
        val (rcMine, outMine, errMine) = capture(d, "run", "list", "--mine", "--json")
        assertEquals(0, rcMine, errMine)
        val mineIds = JsonCodec.decode(RunListJson.serializer(), outMine).runs.map { it.runId }.toSet()
        assertEquals(setOf("service-a:feature/x#10", "mid#20", "leaf#30"), mineIds)

        // `-j service-a --all --status failure --limit 1` filters status and caps output across all branches.
        val (rcFail, outFail, errFail) = capture(d, "run", "list", "-j", "service-a", "--all", "--status", "failure", "--limit", "1", "--json")
        assertEquals(0, rcFail, errFail)
        val failRuns = JsonCodec.decode(RunListJson.serializer(), outFail).runs
        assertEquals(1, failRuns.size)
        assertEquals(RunStatus.FAILURE, failRuns.single().status)
    }

    @Test
    fun `run watch recovers from 2 transient 500s and building=false null result, while CLI-03 rejects conflicting -P`(@TempDir home: Path) {
        val buildCalls = AtomicInteger(0)
        val mock =
            givenJenkins {
                job(svc) { child("dev") {} }
                dynamicEndpoint("/job/Platform/job/CI-Service-A/job/dev/42/api/json") {
                    when (buildCalls.incrementAndGet()) {
                        1 -> 500 to "transient-1"
                        2 -> 500 to "transient-2"
                        3 -> 200 to """{"number":42,"building":true,"result":null,"timestamp":1000,"duration":500,"url":"https://jenkins.example.com/job/Platform/job/CI-Service-A/job/dev/42/"}"""
                        4 -> 200 to """{"number":42,"building":false,"result":null,"timestamp":1000,"duration":500,"url":"https://jenkins.example.com/job/Platform/job/CI-Service-A/job/dev/42/"}"""
                        else -> 200 to """{"number":42,"building":false,"result":"SUCCESS","timestamp":1000,"duration":500,"url":"https://jenkins.example.com/job/Platform/job/CI-Service-A/job/dev/42/"}"""
                    }
                }
            }
        var clock = 0L
        val d = deps(home, mock, sleep = { clock += it }, now = { clock })
        val (rc, out, err) = capture(d, "run", "watch", "service-a:dev#42", "--timeout", "2m", "--json")
        assertEquals(0, rc, err)
        assertTrue("\"success\"" in out, out)
        assertEquals(5, buildCalls.get())

        // CLI-03: conflicting global `-P work` and subcommand `-P personal` exits 10.
        val (rcConflict, _, _) = capture(d, "-P", "work", "run", "list", "-P", "personal")
        assertEquals(10, rcConflict)
    }

    @Test
    fun `run view human output warns on 404 wfapi, run log --tail --downstream drops exact head, and PowerShell completion avoids -like wildcard crash`(@TempDir home: Path) {
        val mock =
            givenJenkins {
                job(svc) {
                    run(14, result = RunStatus.SUCCESS, timestampMillis = 1_000L, duration = 2.seconds) {
                        consoleText("line-1\nline-2\nline-3\nline-4") // no trailing LF
                        disableWfApi()
                        downstream("Platform/E2E", number = 99, result = RunStatus.FAILURE) {
                            consoleText("ds-1\nds-2\nds-3")
                        }
                    }
                }
            }
        val d = deps(home, mock, "jobs:\n  service-a: { path: $svc }\n  e2e: { path: Platform/E2E }\n")

        // Human `run view` succeeds and warns on stderr when wfapi returns 404.
        val (rcView, outView, errView) = capture(d, "run", "view", "service-a#14")
        assertEquals(0, rcView, errView)
        assertTrue("service-a#14" in outView, outView)
        assertTrue("wfapi" in errView.lowercase() || "stage" in errView.lowercase(), errView)

        // `run log --tail 2 --downstream` drops lines 1..2 of parent, keeps last 2 without fabricating trailing LF on parent tail, and appends downstream tail.
        val rawLogOut = ByteArrayOutputStream()
        val logDeps =
            CliDependencies(
                configDirProvider = d.configDirProvider,
                envProvider = d.envProvider,
                workingDirProvider = d.workingDirProvider,
                processRunner = d.processRunner,
                credentialStoreFactory = d.credentialStoreFactory,
                clientFactory = d.clientFactory,
                sleepMillis = d.sleepMillis,
                nowMillis = d.nowMillis,
                rawOut = rawLogOut,
                isStdoutTty = { false },
            )
        val (rcLog, _, errLog) = capture(logDeps, "run", "log", "service-a#14", "--tail", "2", "--downstream")
        val outLog = rawLogOut.toByteArray().decodeToString()
        assertEquals(0, rcLog, errLog)
        assertFalse("line-1" in outLog, outLog)
        assertFalse("line-2" in outLog, outLog)
        assertTrue("line-3\nline-4" in outLog, outLog)
        assertFalse("ds-1" in outLog, outLog)
        assertTrue("ds-2\nds-3" in outLog, outLog)

        // PowerShell completion script uses StartsWith, $cursorPosition, and root value-taking options.
        val (rcComp, outComp, errComp) = capture(d, "completion", "powershell")
        assertEquals(0, rcComp, errComp)
        assertTrue("StartsWith(\$wordToComplete" in outComp, outComp)
        assertTrue("\$cursorPosition" in outComp, outComp)
        assertTrue("\$rootValOpts" in outComp, outComp)
        assertFalse("-like \"\$wordToComplete*\"" in outComp, outComp)
    }
}

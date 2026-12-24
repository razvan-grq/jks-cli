package io.jnkscli.cli.links

import com.github.ajalt.clikt.core.BaseCliktCommand
import io.jnkscli.cli.CliDependencies
import io.jnkscli.cli.JnksCommand
import io.jnkscli.cli.JobParamsJson
import io.jnkscli.cli.RunListJson
import io.jnkscli.cli.RunViewJson
import io.jnkscli.cli.StatusSnapshotJson
import io.jnkscli.cli.milestone2.TriggerIntegrationHarness
import io.jnkscli.core.io.AtomicFileWriter
import io.jnkscli.core.io.JsonCodec
import io.jnkscli.core.model.ProcessResult
import io.jnkscli.core.model.ProcessRunner
import io.jnkscli.core.model.RunStatus
import io.jnkscli.core.model.Spec
import io.jnkscli.jenkins.fixtures.MockJenkinsServer
import io.jnkscli.jenkins.fixtures.givenJenkins
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Links copied from the browser, used in place of run IDs and jobs. */
@Spec("NAMING-04", "COMMANDS-13")
class JenkinsLinksIntegrationTest : TriggerIntegrationHarness() {
    private val base = "https://jenkins.example.com/ci"
    private val multibranch = "Platform/CI-Service-A"
    private val multibranchLink = "$base/job/Platform/job/CI-Service-A"
    private val featureLink = "$multibranchLink/job/feature%252Fx"
    private val profile = "jobs:\n  service-a: { path: $multibranch }\n  hotfix: { path: Platform/CI-Service-A/PR-7 }\n"

    private fun server(): MockJenkinsServer =
        givenJenkins(base) {
            job(multibranch) {
                child("feature/x") { run(14, result = RunStatus.FAILURE) }
                child("PR-7") { run(3, result = RunStatus.SUCCESS) }
            }
            job("Platform/Nightly") { run(5, result = RunStatus.SUCCESS) }
            rawEndpoint("/job/Platform/job/CI-Service-A/job/feature%252Fx/14/consoleText", "from the log\n")
        }

    @Test
    fun `a build link stands for the run ID it points at`(@TempDir home: Path) {
        val links =
            mapOf(
                "$featureLink/14/" to "service-a:feature/x#14",
                "$featureLink/14/console" to "service-a:feature/x#14",
                "$base/view/all/job/Platform/view/All/job/CI-Service-A/view/default/job/feature%252Fx/14/artifact/a b.txt?x={1}#L3" to
                    "service-a:feature/x#14",
                "$multibranchLink/job/PR-7/3/" to "hotfix#3",
                "$base/job/Platform/job/Nightly/5" to "Platform/Nightly#5",
            )
        for ((link, runId) in links) {
            val d = deps(home, server(), profile)
            val (rc, out, err) = capture(d, "run", "view", link, "--json")
            assertEquals(0, rc, "$link: $err")
            assertEquals(runId, JsonCodec.decode(RunViewJson.serializer(), out).runId, link)
            assertEquals(0, capture(d, "run", "view", runId).first, "$runId must be a run ID that works on its own")
        }
        val log = home.resolve("console.txt")
        assertEquals(0, capture(deps(home, server(), profile), "run", "log", "$featureLink/14/console", "-o", log.toString()).first)
        assertEquals("from the log\n", log.readText())
    }

    @Test
    fun `a job link stands for the job and branch it points at`(@TempDir home: Path) {
        val mock = server()
        val d = deps(home, mock, profile)

        fun listed(vararg args: String): List<String> {
            val (rc, out, err) = capture(d, "run", "list", "--json", *args)
            assertEquals(0, rc, "${args.toList()}: $err")
            return JsonCodec.decode(RunListJson.serializer(), out).runs.map { it.runId }
        }
        assertEquals(listOf("service-a:feature/x#14"), listed("-j", "$featureLink/"))
        assertEquals(listOf("service-a:feature/x#14"), listed("-j", multibranchLink, "-b", "feature/x"))
        assertEquals(listOf("hotfix#3"), listed("-j", "$multibranchLink/job/PR-7/changes"))
        assertEquals(listOf("Platform/Nightly#5"), listed("-j", "$base/view/all/job/Platform/job/Nightly/"))

        val (rc, out, err) = capture(d, "status", "--json", "-j", featureLink)
        assertEquals(0, rc, err)
        assertEquals("service-a:feature/x", JsonCodec.decode(StatusSnapshotJson.serializer(), out).target)

        val (paramsRc, params, paramsErr) = capture(d, "job", "params", featureLink, "--json")
        assertEquals(0, paramsRc, paramsErr)
        assertEquals("feature/x", JsonCodec.decode(JobParamsJson.serializer(), params).child)
    }

    @Test
    @Spec("NAMING-04", "CONFIG-04")
    fun `the branch of the current checkout does not narrow a link`(@TempDir home: Path) {
        val mock = server()
        val plain = deps(home, mock, profile)
        val onMain =
            CliDependencies(
                configDirProvider = plain.configDirProvider,
                envProvider = plain.envProvider,
                workingDirProvider = plain.workingDirProvider,
                processRunner = checkoutOf("main"),
                credentialStoreFactory = plain.credentialStoreFactory,
                clientFactory = plain.clientFactory,
                isStdoutTty = plain.isStdoutTty,
            )
        assertEquals(14, capture(onMain, "run", "list", "-j", "hotfix").first, "a name still means the branch you are on")
        for (link in listOf("$multibranchLink/job/PR-7/", "$base/job/Platform/job/Nightly/", "$multibranchLink/")) {
            val (rc, out, err) = capture(onMain, "run", "list", "-q", "-j", link)
            assertEquals(0, rc, "$link: $err")
            assertTrue(out.isNotBlank(), link)
        }
    }

    private fun checkoutOf(branch: String) =
        object : ProcessRunner {
            override fun run(
                command: List<String>,
                workingDir: String?,
                timeoutMillis: Long,
            ): ProcessResult =
                when {
                    "--is-inside-work-tree" in command -> ProcessResult(0, "true\n", "")
                    "--show-current" in command -> ProcessResult(0, "$branch\n", "")
                    else -> ProcessResult(1, "", "")
                }
        }

    @Test
    @Spec("NAMING-04", "TRIGGER-06", "TRIGGER-07")
    fun `starting from a link keeps every guard of the job it points at`(@TempDir home: Path) {
        val mock =
            givenJenkins(base) {
                job(multibranch) {
                    child("main") { branchHead() }
                    child("dev") { branchHead() }
                    child("PR-8") { changeRequest(id = "8", sourceBranch = "dev") }
                }
                job("Platform/Nightly") {}
                triggerReturnsQueueId(multibranch, 41L, child = "dev")
            }
        val d = deps(home, mock, "jobs:\n  service-a: { path: $multibranch }\n")
        assertEquals(13, capture(d, "run", "start", "$multibranchLink/job/main/", "--queue-timeout", "0s").first)
        assertEquals(13, capture(d, "run", "start", "$base/job/Platform/job/Nightly/", "--queue-timeout", "0s").first)
        assertEquals(10, capture(d, "run", "start", "$multibranchLink/job/dev/14/", "--queue-timeout", "0s").first)
        assertEquals(emptyList(), posts(mock))

        val (rc, _, err) = capture(d, "run", "start", "$multibranchLink/job/dev/", "--queue-timeout", "0s")
        assertEquals(0, rc, err)
        assertEquals(listOf("$multibranchLink/job/dev/build"), posts(mock), "a link starts the job it points at, not its merge request")
    }

    @Test
    @Spec("NAMING-04", "CONFIG-02")
    fun `a link for another profile names that profile and sends nothing`(@TempDir home: Path) {
        val mock = server()
        val d = deps(home, mock, profile)

        fun addProfile(
            name: String,
            url: String,
        ) = AtomicFileWriter.writeUtf8(home.resolve(".config/jnks/profiles/$name.yaml"), "url: $url\nuser: jdoe\n")
        addProfile("personal", "https://jenkins.example.com/other")

        val (rc, out, err) = capture(d, "run", "view", "https://jenkins.example.com/other/job/A/14/")
        assertEquals(10, rc)
        assertEquals("", out)
        assertTrue("belongs to profile 'personal'" in err && "'work'" in err, err)
        assertTrue("-P personal" in err && "jnks profile use personal" in err, err)

        addProfile("second", "https://jenkins.example.com/other")
        val ambiguous = capture(d, "status", "-j", "https://jenkins.example.com/other/job/A/").third
        assertTrue("'personal'" in ambiguous && "'second'" in ambiguous && "-P" in ambiguous, ambiguous)

        for (foreign in listOf("https://elsewhere.example.com/job/A/14/", "http://jenkins.example.com/ci/job/A/14/", "https://jenkins.example.com/cix/job/A/14/")) {
            val (foreignRc, _, foreignErr) = capture(d, "run", "view", foreign)
            assertEquals(10, foreignRc, foreign)
            assertTrue("no profile" in foreignErr.lowercase() && "jnks init" in foreignErr, foreignErr)
        }
        assertEquals(emptyList(), mock.recordedRequests.map { it.url })
    }

    @Test
    fun `an unusable link is refused with the way forward`(@TempDir home: Path) {
        val mock = server()
        val d = deps(home, mock, profile)

        fun refusal(vararg args: String): String {
            val (rc, out, err) = capture(d, *args)
            assertEquals(10, rc, "${args.toList()}: $out $err")
            return err
        }
        assertTrue("jnks run list -j" in refusal("run", "view", "$multibranchLink/"))
        val buildForJob = refusal("status", "-j", "$featureLink/14/")
        assertTrue("jnks run view 'service-a:feature/x#14'" in buildForJob && "-j 'service-a' -b 'feature/x'" in buildForJob, buildForJob)
        assertTrue("lastBuild" in refusal("run", "view", "$featureLink/lastBuild/console"))
        assertTrue("does not point to a job or build" in refusal("run", "view", "$base/computer/"))
        assertTrue("feature/x" in refusal("run", "list", "-j", featureLink, "-b", "dev"))
        assertTrue("--all lists every branch" in refusal("run", "list", "-j", featureLink, "--all"))
        for (args in listOf(arrayOf("run", "view", "https://jdoe:s3cret@jenkins.example.com/ci/job/A/14/"), arrayOf("run", "url", "https://jdoe:s3/cret@jenkins.example.com/ci/job/A/14/"), arrayOf("status", "-j", "https://jdoe:s3#cret@jenkins.example.com/ci/job/A/"))) {
            val err = refusal(*args)
            assertTrue("credentials" in err && "s3" !in err, err)
        }
        assertEquals(emptyList(), mock.recordedRequests.map { it.url })
    }

    @Test
    @Spec("COMMANDS-13", "NAMING-04")
    fun `run url prints a link that leads back to the same run`(@TempDir home: Path) {
        val mock = server()
        val d = deps(home, mock, profile)
        for (runId in listOf("service-a:feature/x#14", "hotfix#3", "Platform/Nightly#5")) {
            val (rc, out, err) = capture(d, "run", "url", runId)
            assertEquals(0, rc, err)
            val (_, json, _) = capture(d, "run", "url", out.trim(), "--json")
            assertTrue("\"run_id\": \"$runId\"" in json && "\"url\": \"${out.trim()}\"" in json, json)
        }
        assertEquals("$featureLink/14/", capture(d, "run", "url", "service-a:feature/x#14").second.trim())
        assertEquals(10, capture(d, "run", "url", "service-a#q7").first)
        assertEquals(emptyList(), mock.recordedRequests.map { it.url })
    }

    /** Every command that takes a run or a job must take links too, including commands added later. */
    @Test
    fun `no command that takes a run or a job forgets about links`(@TempDir home: Path) {
        val mock = server()
        val d = deps(home, mock, profile)
        val foreign = "https://elsewhere.example.com/job/A/"
        val checked =
            leafCommands(JnksCommand(d)).flatMap { (path, command) ->
                val arguments = command.registeredArguments().map { it.name }
                val named = arguments.map { mapOf("run" to "${foreign}14/", "target" to foreign)[it] ?: "x" }
                buildList {
                    if ("run" in arguments || "target" in arguments) add(path + named)
                    if (command.registeredOptions().any { "--job" in it.names }) add(path + named.filter { it == "x" } + listOf("-j", foreign))
                }
            }
        assertTrue(checked.size >= 15, "found only ${checked.size} inputs: $checked")
        for (args in checked) {
            val (rc, _, err) = capture(d, *args.toTypedArray())
            assertTrue(
                rc == 10 && "No profile" in err,
                "'jnks ${args.joinToString(" ")}' does not read Jenkins links. Resolve the run with CliContext.resolveRunInput, " +
                    "or the job with CliContext.selectJob, instead of parsing it in the command. Got exit $rc: $err",
            )
        }
        assertEquals(emptyList(), mock.recordedRequests.map { it.url })
    }

    private fun leafCommands(
        command: BaseCliktCommand<*>,
        path: List<String> = emptyList(),
    ): List<Pair<List<String>, BaseCliktCommand<*>>> {
        val children = command.registeredSubcommands()
        return if (children.isEmpty()) listOf(path to command) else children.flatMap { leafCommands(it, path + it.commandName) }
    }
}

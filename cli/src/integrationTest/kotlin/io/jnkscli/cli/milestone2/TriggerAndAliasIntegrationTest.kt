package io.jnkscli.cli.milestone2

import io.jnkscli.cli.*

import com.github.ajalt.clikt.testing.test
import io.jnkscli.core.config.AliasesOverlayYaml
import io.jnkscli.core.config.ConfigLoader
import io.jnkscli.core.config.GlobalConfigYaml
import io.jnkscli.core.config.JobAliasesOverlayYaml
import io.jnkscli.core.config.JobConfigYaml
import io.jnkscli.core.config.ProfileConfigYaml
import io.jnkscli.core.config.ProtectedParamRuleYaml
import io.jnkscli.core.io.AtomicFileWriter
import io.jnkscli.core.io.JsonCodec
import io.jnkscli.core.io.YamlCodec
import io.jnkscli.core.model.Credential
import io.jnkscli.core.model.ExitCode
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
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TriggerAndAliasIntegrationTest {
    private val nonGitRunner =
        object : ProcessRunner {
            override fun run(
                command: List<String>,
                workingDir: String?,
                timeoutMillis: Long,
            ): ProcessResult = ProcessResult(exitCode = 128, stdout = "", stderr = "not a git repo")
        }

    private fun gitRunnerFor(
        remoteUrl: String = "git@github.com:org/service-a.git",
        branch: String = "feature/login",
    ): ProcessRunner =
        object : ProcessRunner {
            override fun run(
                command: List<String>,
                workingDir: String?,
                timeoutMillis: Long,
            ): ProcessResult =
                when {
                    command.contains("--is-inside-work-tree") -> ProcessResult(0, "true\n", "")
                    command.contains("remote") && !command.contains("get-url") -> ProcessResult(0, "origin\n", "")
                    command.contains("get-url") -> ProcessResult(0, "$remoteUrl\n", "")
                    command.contains("--show-current") -> ProcessResult(0, "$branch\n", "")
                    command.contains("@{u}") -> ProcessResult(0, "origin/$branch\n", "")
                    else -> ProcessResult(1, "", "unsupported")
                }
        }

    private fun buildDeps(
        homeDir: Path,
        mock: MockJenkinsServer,
        processRunner: ProcessRunner = nonGitRunner,
        env: Map<String, String> = emptyMap(),
        isStdoutTty: () -> Boolean = { false },
        isStdinTty: () -> Boolean = isStdoutTty,
        terminalWidth: () -> Int? = { null },
        lineReader: (String) -> String? = { null },
        passwordReader: (String) -> String? = { null },
        nowMillis: () -> Long = { 1_000_000L },
        sleepMillis: suspend (Long) -> Unit = {},
    ): CliDependencies {
        val configDir = homeDir.resolve(".config/jnks")
        val credsPath = configDir.resolve("credentials.yaml")
        return CliDependencies(
            configDirProvider = { configDir },
            envProvider = { env },
            workingDirProvider = { homeDir },
            processRunner = processRunner,
            credentialStoreFactory = { FileCredentialStore(credsPath, homeDir = homeDir) },
            clientFactory = { cfg -> JenkinsClient(cfg, engine = mock.engine) },
            passwordReader = passwordReader,
            lineReader = lineReader,
            sleepMillis = sleepMillis,
            nowMillis = nowMillis,
            minPollIntervalMillis = 5_000L,
            isStdoutTty = isStdoutTty,
            isStdinTty = isStdinTty,
            terminalWidth = terminalWidth,
        )
    }

    private fun seedM2Profile(
        homeDir: Path,
        baseUrl: String = "https://jenkins.example.com",
        requireTtyForProtected: Boolean = true,
        allowUnlistedJobs: Boolean = false,
    ) {
        val configDir = homeDir.resolve(".config/jnks")
        AtomicFileWriter.writeUtf8(
            configDir.resolve("config.yaml"),
            YamlCodec.encode(
                GlobalConfigYaml.serializer(),
                GlobalConfigYaml(
                    defaultProfile = "work",
                    protectedBranches = listOf("main", "release/*"),
                    protectedParams = mapOf("TARGET_ENV" to ProtectedParamRuleYaml(listOf("NONE", "STAGING"))),
                    aliases = mapOf("clean" to mapOf("CLEAN_WS" to "true")),
                ),
            ),
        )
        ConfigLoader.saveProfile(
            configDir,
            "work",
            ProfileConfigYaml(
                url = baseUrl,
                user = "jdoe",
                allowUnlistedJobs = allowUnlistedJobs,
                requireTtyForProtected = requireTtyForProtected,
                jobs =
                    mapOf(
                        "service-a" to
                            JobConfigYaml(
                                path = "Platform/CI-Service-A",
                                repoMatch = "*/service-a",
                                triggerable = true,
                                protectedParams = mapOf("DEPLOY" to ProtectedParamRuleYaml(listOf("false"))),
                                paramAliases = mapOf("env" to "TARGET_ENV", "e2e" to "RUN_E2E"),
                                aliases = mapOf("smoke" to mapOf("RUN_E2E" to "true")),
                            ),
                        "service-a-e2e" to
                            JobConfigYaml(
                                path = "Platform/Test/Service-A-E2E",
                                triggerable = false,
                            ),
                    ),
            ),
        )
        AtomicFileWriter.writeUtf8(
            configDir.resolve("profiles/work.aliases.yaml"),
            YamlCodec.encode(
                AliasesOverlayYaml.serializer(),
                AliasesOverlayYaml(
                    aliases = mapOf("no-e2e" to mapOf("RUN_E2E" to "false")),
                    jobs =
                        mapOf(
                            "service-a" to
                                JobAliasesOverlayYaml(
                                    paramAliases = mapOf("filter" to "TEST_FILTER"),
                                    aliases = mapOf("smoke" to mapOf("TEST_FILTER" to "SMOKE", "RUN_E2E" to "true")),
                                ),
                        ),
                ),
            ),
        )
        val store = FileCredentialStore(configDir.resolve("credentials.yaml"), homeDir = homeDir)
        store.save("work", Credential(Origin.parse(baseUrl), "tok-123"))
    }

    @Test
    @Spec("TRIGGER-01", "TRIGGER-02")
    fun `job list, job params, alias list, and alias show work across config layers`(
        @TempDir homeDir: Path,
    ) {
        val mock =
            givenJenkins {
                job("Platform/CI-Service-A") {
                    child("feature/login") {
                        param("TEST_FILTER", default = "ALL", description = "Test glob")
                        param("RUN_E2E", default = "false", type = "BooleanParameterDefinition")
                        param("TARGET_ENV", choices = listOf("NONE", "STAGING", "PROD"), default = "NONE")
                        param("API_SECRET", isPassword = true)
                    }
                    child("feature/unbuilt") {}
                }
            }
        seedM2Profile(homeDir, mock.baseUrl)
        val deps = buildDeps(homeDir, mock, processRunner = gitRunnerFor())

        // 1. job list --json
        val jobListRes = JnksCommand(deps).test(listOf("job", "list", "--json"))
        assertEquals(0, jobListRes.statusCode)
        val jobList = JsonCodec.decode(JobListJson.serializer(), jobListRes.stdout)
        assertEquals(2, jobList.jobs.size)
        assertTrue(jobList.jobs.first { it.alias == "service-a" }.triggerable)
        assertFalse(jobList.jobs.first { it.alias == "service-a-e2e" }.triggerable)

        // 2. job params --json (with param_aliases & password redaction)
        val paramsRes = JnksCommand(deps).test(listOf("job", "params", "service-a:feature/login", "--json"))
        assertEquals(0, paramsRes.statusCode)
        val paramsJson = JsonCodec.decode(JobParamsJson.serializer(), paramsRes.stdout)
        assertEquals(4, paramsJson.parameters.size)
        assertEquals(listOf("filter"), paramsJson.parameters.first { it.name == "TEST_FILTER" }.paramAliases)
        assertTrue(paramsJson.parameters.first { it.name == "API_SECRET" }.isPassword)

        // 3. job params on unbuilt branch prints friendly message instead of crashing
        val unbuiltRes = JnksCommand(deps).test(listOf("job", "params", "-j", "service-a", "-b", "feature/unbuilt"))
        assertEquals(0, unbuiltRes.statusCode)
        assertTrue(unbuiltRes.stdout.contains("No parameterDefinitions registered"))

        // 4. alias list & alias show (overlay wins over inline)
        val aliasListRes = JnksCommand(deps).test(listOf("alias", "list", "-j", "service-a", "--json"))
        assertEquals(0, aliasListRes.statusCode)
        val aliasList = JsonCodec.decode(AliasListJson.serializer(), aliasListRes.stdout)
        assertTrue(aliasList.aliases.any { it.name == "smoke" && it.source == "job.aliases.yaml" })
        assertTrue(aliasList.paramAliases.any { it.shortName == "filter" && it.targetParam == "TEST_FILTER" })

        val showRes = JnksCommand(deps).test(listOf("alias", "show", "smoke", "-j", "service-a", "--json"))
        assertEquals(0, showRes.statusCode)
        val showJson = JsonCodec.decode(AliasShowJson.serializer(), showRes.stdout)
        assertEquals(mapOf("TEST_FILTER" to "SMOKE", "RUN_E2E" to "true"), showJson.parameters)

        // 5. unknown alias exits 10
        assertEquals(
            ExitCode.USAGE_OR_VALIDATION.code,
            executeWithExitTrap(JnksCommand(deps), arrayOf("alias", "show", "nonexistent", "-j", "service-a")),
        )
    }

    @Test
    @Spec("TRIGGER-03", "TRIGGER-04", "TRIGGER-05", "TRIGGER-06", "TRIGGER-07")
    fun `run start enforces preflight validation, MR default targeting, safety guards, dry-run, and queue handoff`(
        @TempDir homeDir: Path,
    ) {
        val mock =
            givenJenkins {
                triggerReturnsQueueId("Platform/CI-Service-A", queueId = 701L, child = "PR-403")
                triggerReturnsQueueId("Platform/CI-Service-A", queueId = 702L, child = "feature/login")
                triggerReturnsQueueId("Platform/CI-Service-A", queueId = 703L, child = "main")
                queueItem(701L, "Platform/CI-Service-A", child = "PR-403", executableNumber = 19)
                queueItem(702L, "Platform/CI-Service-A", child = "feature/login", executableNumber = null)
                queueItem(703L, "Platform/CI-Service-A", child = "main", cancelled = true)
                job("Platform/CI-Service-A") {
                    child("main") {
                        param("TARGET_ENV", choices = listOf("NONE", "STAGING", "PROD"), default = "NONE")
                        param("DEPLOY", default = "false")
                    }
                    child("feature/login") {
                        param("TEST_FILTER", default = "ALL")
                        param("RUN_E2E", default = "false")
                        param("TARGET_ENV", choices = listOf("NONE", "STAGING", "PROD"), default = "NONE")
                        param("DEPLOY", default = "false")
                    }
                    child("PR-403") {
                        changeRequest(
                            id = "403",
                            sourceBranch = "feature/login",
                            targetBranch = "main",
                            title = "feat: login fix #403",
                            provider = "github",
                        )
                        param("TEST_FILTER", default = "ALL")
                        param("RUN_E2E", default = "false")
                        param("TARGET_ENV", choices = listOf("NONE", "STAGING", "PROD"), default = "NONE")
                        param("DEPLOY", default = "false")
                    }
                }
            }
        seedM2Profile(homeDir, mock.baseUrl, requireTtyForProtected = true)
        val clock = AtomicLong(1_000_000L)
        val deps =
            buildDeps(
                homeDir = homeDir,
                mock = mock,
                processRunner = gitRunnerFor(branch = "feature/login"),
                isStdoutTty = { false },
                nowMillis = { clock.get() },
                sleepMillis = { ms -> clock.addAndGet(ms) },
            )

        // 1. Unknown parameter sends ZERO POST requests and exits 10
        val badParamRc =
            executeWithExitTrap(JnksCommand(deps), arrayOf("run", "start", "-p", "TYPO=1"))
        assertEquals(ExitCode.USAGE_OR_VALIDATION.code, badParamRc)
        assertTrue(mock.recordedRequests.none { it.method == "POST" })

        // 2. Invalid choice sends ZERO POST requests and exits 10
        val badChoiceRc =
            executeWithExitTrap(JnksCommand(deps), arrayOf("run", "start", "-p", "env=QA"))
        assertEquals(ExitCode.USAGE_OR_VALIDATION.code, badChoiceRc)
        assertTrue(mock.recordedRequests.none { it.method == "POST" })

        // 3. Unlisted job & triggerable:false exit 13 (even with --dry-run)
        assertEquals(
            ExitCode.SAFETY_REFUSED.code,
            executeWithExitTrap(JnksCommand(deps), arrayOf("run", "start", "-j", "service-a-e2e", "--dry-run")),
        )
        assertEquals(
            ExitCode.SAFETY_REFUSED.code,
            executeWithExitTrap(JnksCommand(deps), arrayOf("run", "start", "-j", "Other/Unlisted", "--dry-run")),
        )

        // 4. Protected param (PROD) refused exit 13 (even with --dry-run)
        assertEquals(
            ExitCode.SAFETY_REFUSED.code,
            executeWithExitTrap(JnksCommand(deps), arrayOf("run", "start", "-p", "env=PROD", "--dry-run")),
        )

        // 5. Protected branch (main) without --allow-protected exits 13, and with --allow-protected without TTY exits 13
        assertEquals(
            ExitCode.SAFETY_REFUSED.code,
            executeWithExitTrap(JnksCommand(deps), arrayOf("run", "start", "service-a:main")),
        )
        assertEquals(
            ExitCode.SAFETY_REFUSED.code,
            executeWithExitTrap(JnksCommand(deps), arrayOf("run", "start", "service-a:main", "--allow-protected")),
        )
        assertTrue(mock.recordedRequests.none { it.method == "POST" })

        // 6. --dry-run on branch with open PR targets PR-403 (sourceBranch feature/login is NOT protected) and sends 0 POSTs
        val dryRes = JnksCommand(deps).test(listOf("run", "start", "-a", "smoke", "-p", "e2e=false", "--dry-run", "--json"))
        assertEquals(0, dryRes.statusCode)
        val dryJson = JsonCodec.decode(RunStartJson.serializer(), dryRes.stdout)
        assertTrue(dryJson.dryRun)
        assertEquals("PR-403", dryJson.child)
        assertTrue(dryJson.changeRequest)
        assertEquals("feature/login", dryJson.sourceBranch)
        assertEquals("SMOKE", dryJson.parameters["TEST_FILTER"])
        assertEquals("false", dryJson.parameters["RUN_E2E"])
        assertTrue(mock.recordedRequests.none { it.method == "POST" })

        // 7. Live run start defaults to PR-403 and resolves assigned build #19
        val prStartRes = JnksCommand(deps).test(listOf("run", "start", "-a", "smoke", "--json"))
        assertEquals(0, prStartRes.statusCode)
        val prStartJson = JsonCodec.decode(RunStartJson.serializer(), prStartRes.stdout)
        assertEquals("service-a:PR-403#19", prStartJson.runId)
        assertEquals(19, prStartJson.number)
        assertEquals(RunStatus.RUNNING, prStartJson.status)

        // 8. --branch-job targets feature/login directly; still queued after --queue-timeout returns #q702 with exit 0
        val branchRes =
            JnksCommand(deps).test(listOf("run", "start", "--branch-job", "--queue-timeout", "2s", "--json"))
        assertEquals(0, branchRes.statusCode)
        val branchJson = JsonCodec.decode(RunStartJson.serializer(), branchRes.stdout)
        assertEquals("service-a:feature/login#q702", branchJson.runId)
        assertEquals(702L, branchJson.queueId)
        assertEquals(RunStatus.QUEUED, branchJson.status)

        // 9. Protected trigger WITH TTY + "y" succeeds, and cancelled queue item exits 5
        val ttyDeps =
            buildDeps(
                homeDir = homeDir,
                mock = mock,
                processRunner = gitRunnerFor(branch = "main"),
                isStdoutTty = { true },
                lineReader = { "y" },
            )
        val cancelledRc =
            executeWithExitTrap(
                JnksCommand(ttyDeps),
                arrayOf("run", "start", "service-a:main", "--allow-protected"),
            )
        assertEquals(ExitCode.QUEUE_CANCELLED.code, cancelledRc)

        // 10. TRIGGER-06 regression: stdout TTY with piped stdin must refuse even if lineReader returns "y"
        val pipedStdinDeps =
            buildDeps(
                homeDir = homeDir,
                mock = mock,
                processRunner = gitRunnerFor(branch = "main"),
                isStdoutTty = { true },
                isStdinTty = { false },
                lineReader = { "y" },
            )
        val pipedRc =
            executeWithExitTrap(
                JnksCommand(pipedStdinDeps),
                arrayOf("run", "start", "service-a:main", "--allow-protected"),
            )
        assertEquals(ExitCode.SAFETY_REFUSED.code, pipedRc)
    }

    @Test
    @Spec("TRIGGER-05")
    fun `run start --watch --save watches triggered build to completion and archives it`(
        @TempDir homeDir: Path,
    ) {
        val mock =
            givenJenkins {
                triggerReturnsQueueId("Platform/CI-Service-A", queueId = 801L, child = "feature/login")
                queueItem(801L, "Platform/CI-Service-A", child = "feature/login", executableNumber = 25)
                job("Platform/CI-Service-A") {
                    child("feature/login") {
                        param("TEST_FILTER", default = "ALL")
                        run(25, result = RunStatus.SUCCESS) {
                            consoleText("Build #25 OK\n")
                            artifact("out.txt", "hello-artifact")
                        }
                    }
                }
            }
        seedM2Profile(homeDir, mock.baseUrl)
        val deps = buildDeps(homeDir, mock, processRunner = gitRunnerFor(branch = "feature/login"))
        val saveDir = homeDir.resolve("saved-run-25")

        val res =
            JnksCommand(deps).test(
                listOf("run", "start", "--watch", "--save", saveDir.toString(), "--json"),
            )
        assertEquals(0, res.statusCode)
        val startJson = JsonCodec.decode(RunStartJson.serializer(), res.stdout)
        assertEquals("service-a:feature/login#25", startJson.runId)
        assertEquals(RunStatus.SUCCESS, startJson.status)
        assertNotNull(startJson.watchResult)
        assertEquals(saveDir.toString(), startJson.watchResult!!.savedTo)
        assertTrue(Files.isRegularFile(saveDir.resolve("metadata.json")))
        assertTrue(Files.isRegularFile(saveDir.resolve("console.txt")))
    }

    @Test
    @Spec("COMMANDS-02")
    fun `run list includes associated MR and PR jobs, round-trips PR runId, and hints on empty jobs profile`(
        @TempDir homeDir: Path,
    ) {
        val mock =
            givenJenkins {
                job("Platform/CI-Service-A") {
                    child("feature/login") {
                        run(10, result = RunStatus.SUCCESS, user = "other-dev")
                    }
                    child("PR-403") {
                        changeRequest(
                            id = "403",
                            sourceBranch = "feature/login",
                            targetBranch = "main",
                            title = "feat: login fix #403",
                            provider = "github",
                        )
                        run(7, result = RunStatus.SUCCESS, user = "other-dev")
                    }
                }
            }
        seedM2Profile(homeDir, mock.baseUrl)
        val deps = buildDeps(homeDir, mock, processRunner = gitRunnerFor(branch = "feature/login"))

        // 1. Default run list inside mapped repo includes BOTH branch run and PR-403 run
        val listRes = JnksCommand(deps).test(listOf("run", "list", "--json"))
        assertEquals(0, listRes.statusCode)
        val listJson = JsonCodec.decode(RunListJson.serializer(), listRes.stdout)
        val runIds = listJson.runs.map { it.runId }.toSet()
        assertEquals(setOf("service-a:feature/login#10", "service-a:PR-403#7"), runIds)
        assertEquals("feat: login fix #403", listJson.runs.first { it.runId == "service-a:PR-403#7" }.title)

        // 2. --mine also includes associated PR-403 run on the current branch
        val mineRes = JnksCommand(deps).test(listOf("run", "list", "--mine", "--json"))
        assertEquals(0, mineRes.statusCode)
        val mineIds = JsonCodec.decode(RunListJson.serializer(), mineRes.stdout).runs.map { it.runId }.toSet()
        assertEquals(setOf("service-a:feature/login#10", "service-a:PR-403#7"), mineIds)

        // 3. PR runId round-trips cleanly into `run view`
        val viewRes = JnksCommand(deps).test(listOf("run", "view", "service-a:PR-403#7", "--json"))
        assertEquals(0, viewRes.statusCode)
        assertEquals("service-a:PR-403#7", JsonCodec.decode(RunViewJson.serializer(), viewRes.stdout).runId)

        // 4. Bare `run list` on empty-jobs profile prints actionable hint
        val configDir = homeDir.resolve(".config/jnks")
        ConfigLoader.saveProfile(
            configDir,
            "emptyjobs",
            ProfileConfigYaml(url = mock.baseUrl, user = "jdoe", jobs = emptyMap()),
        )
        FileCredentialStore(configDir.resolve("credentials.yaml"), homeDir = homeDir)
            .save("emptyjobs", Credential(Origin.parse(mock.baseUrl), "tok-123"))
        val emptyDeps = buildDeps(homeDir, mock, processRunner = nonGitRunner)
        val emptyRes = JnksCommand(emptyDeps).test(listOf("run", "list", "-P", "emptyjobs"))
        assertEquals(0, emptyRes.statusCode)
        assertTrue(emptyRes.stdout.contains("-j <jenkins-path> --all"))
        assertTrue(emptyRes.stdout.contains("jnks job list"))
    }

    @Test
    @Spec("AUTH-05", "CONFIG-05")
    fun `auth login auto-sets default_profile when config yaml has no default even if another profile exists`(
        @TempDir homeDir: Path,
    ) {
        val mock =
            givenJenkins("https://jenkins.example.com") {
                whoAmI("jdoe", authenticated = true)
                requireAuth("jdoe", "tok-abc")
            }
        val configDir = homeDir.resolve(".config/jnks")
        // Pre-create another profile WITHOUT setting default_profile in config.yaml
        ConfigLoader.saveProfile(
            configDir,
            "other",
            ProfileConfigYaml(url = "https://other.example.com", user = "alice"),
        )
        assertEquals(null, ConfigLoader.readDefaultProfile(configDir))

        val inputs = ArrayDeque(listOf("https://jenkins.example.com", "jdoe"))
        val deps =
            buildDeps(
                homeDir = homeDir,
                mock = mock,
                lineReader = { inputs.removeFirstOrNull() },
                passwordReader = { "tok-abc" },
            )
        val loginRes = JnksCommand(deps).test(listOf("auth", "login", "-P", "work"))
        assertEquals(0, loginRes.statusCode)
        assertEquals("work", ConfigLoader.readDefaultProfile(configDir))
    }

    @Test
    @Spec("NAMING-01", "CONFIG-02", "TRIGGER-06", "TRIGGER-07", "TRIGGER-05", "IO-04", "CLI-01")
    fun `target profile prefix, normalized job path guards, queue-timeout 0s, unknown alias job, and save error precedence`(
        @TempDir homeDir: Path,
    ) {
        val mock =
            givenJenkins {
                triggerReturnsQueueId("Platform/CI-Service-A", queueId = 901L, child = "feature/login")
                queueItem(901L, "Platform/CI-Service-A", child = "feature/login", executableNumber = 31)
                job("Platform/CI-Service-A") {
                    child("feature/login") {
                        param("TEST_FILTER", default = "ALL")
                        run(31, result = RunStatus.FAILURE) {
                            consoleText("Failed build #31\n")
                        }
                    }
                }
            }
        seedM2Profile(homeDir, mock.baseUrl, allowUnlistedJobs = true)
        val deps = buildDeps(homeDir, mock, processRunner = gitRunnerFor(branch = "feature/login"))

        // H-1: profile@job:branch parses and resolves profile cleanly, and conflicts with -P exit 10
        val prefixedDry = JnksCommand(deps).test(listOf("run", "start", "work@service-a:feature/login", "--dry-run", "--json"))
        assertEquals(0, prefixedDry.statusCode)
        assertEquals(
            ExitCode.USAGE_OR_VALIDATION.code,
            executeWithExitTrap(JnksCommand(deps), arrayOf("-P", "other", "run", "start", "work@service-a:feature/login", "--dry-run")),
        )

        // H-2: unnormalized job path `/Platform/Test/Service-A-E2E/` still matches triggerable:false (exit 13) even when allow_unlisted_jobs=true!
        assertEquals(
            ExitCode.SAFETY_REFUSED.code,
            executeWithExitTrap(JnksCommand(deps), arrayOf("run", "start", "-j", "/Platform//Test/Service-A-E2E/", "--dry-run")),
        )

        // M-4: unknown -j on alias list / alias show fails with exit 10
        assertEquals(
            ExitCode.USAGE_OR_VALIDATION.code,
            executeWithExitTrap(JnksCommand(deps), arrayOf("alias", "list", "-j", "unknown-job")),
        )
        assertEquals(
            ExitCode.USAGE_OR_VALIDATION.code,
            executeWithExitTrap(JnksCommand(deps), arrayOf("alias", "show", "smoke", "-j", "unknown-job")),
        )

        // M-3: --queue-timeout 0s returns immediate #q901 with exit 0
        val immediateRes =
            JnksCommand(deps).test(listOf("run", "start", "service-a:feature/login", "--queue-timeout", "0s", "--json"))
        assertEquals(0, immediateRes.statusCode)
        val immediateJson = JsonCodec.decode(RunStartJson.serializer(), immediateRes.stdout)
        assertEquals("service-a:feature/login#q901", immediateJson.runId)
        assertEquals(RunStatus.QUEUED, immediateJson.status)

        // IO-04 / R1: foreign non-empty target exits 10 up-front; unwritable save dir on a FAILURE build
        // exits 15 (RUNTIME_ERROR) while preserving status=FAILURE and save_error in JSON.
        val foreignDir = Files.createDirectories(homeDir.resolve("non-empty-foreign"))
        AtomicFileWriter.writeUtf8(foreignDir.resolve("keep.txt"), "do-not-delete")
        val foreignRc =
            executeWithExitTrap(
                JnksCommand(deps),
                arrayOf("run", "watch", "service-a:feature/login#31", "--save", foreignDir.toString(), "--json"),
            )
        assertEquals(ExitCode.USAGE_OR_VALIDATION.code, foreignRc)

        val readOnlyDir = Files.createDirectories(homeDir.resolve("readonly-fail-save"))
        readOnlyDir.toFile().setWritable(false)
        try {
            if (!Files.isWritable(readOnlyDir)) {
                val saveFailRes =
                    JnksCommand(deps).test(
                        listOf("run", "watch", "service-a:feature/login#31", "--save", readOnlyDir.toString(), "--json"),
                    )
                assertEquals(ExitCode.RUNTIME_ERROR.code, saveFailRes.statusCode)
                val watchJson = JsonCodec.decode(RunWatchJson.serializer(), saveFailRes.stdout)
                assertEquals(RunStatus.FAILURE, watchJson.results.single().status)
                assertNotNull(watchJson.results.single().saveError)
            }
        } finally {
            readOnlyDir.toFile().setWritable(true)
        }
    }

    @Test
    @Spec("CLI-06", "CLI-07")
    fun `human tables align columns, sanitize untrusted metadata, truncate PR titles, and respect TTY color rules`(
        @TempDir homeDir: Path,
    ) {
        val hostileTitle = "\u001b]0;pwn\u0007feat\u202E: a very long pull request title that exceeds narrow terminal width"
        val mock =
            givenJenkins {
                job("Platform/CI-Service-A") {
                    child("PR-403") {
                        changeRequest(
                            id = "403",
                            sourceBranch = "feature/login",
                            targetBranch = "main",
                            title = hostileTitle,
                            provider = "github",
                        )
                        run(7, result = RunStatus.SUCCESS, user = "jdoe") {
                            paramValue("NOTE", "\u001b]52;c;ZGF0YQ==\u0007safe-val")
                            artifact("reports/out.txt", "ok")
                        }
                    }
                }
            }
        seedM2Profile(homeDir, mock.baseUrl)

        // 1. TTY with width=75 and color enabled: aligned header, sanitized title, truncated with '...', SGR color preserved
        val ttyDeps =
            buildDeps(
                homeDir = homeDir,
                mock = mock,
                processRunner = gitRunnerFor(branch = "feature/login"),
                isStdoutTty = { true },
                terminalWidth = { 75 },
            )
        val ttyList = JnksCommand(ttyDeps).test(listOf("run", "list"))
        assertEquals(0, ttyList.statusCode)
        assertTrue(ttyList.stdout.startsWith("RUN"), "Expected aligned header row, got:\n${ttyList.stdout}")
        assertTrue(ttyList.stdout.contains("TITLE"))
        assertTrue(ttyList.stdout.contains("service-a:PR-403#7"))
        assertFalse(ttyList.stdout.contains("\u0007"), "OSC/BEL must be stripped from human metadata")
        assertFalse(ttyList.stdout.contains("\u202E"), "Bidi override must be stripped")
        assertTrue(ttyList.stdout.contains("..."), "Long PR title must truncate cleanly on narrow TTY")
        assertTrue(ttyList.stdout.contains("\u001b[32msuccess\u001b[0m"), "TTY SGR color must survive echo, got:\n${ttyList.stdout}")

        // 2. --no-color, NO_COLOR env, and non-TTY emit zero ANSI escapes
        val noColorRes = JnksCommand(ttyDeps).test(listOf("--no-color", "run", "list"))
        assertEquals(0, noColorRes.statusCode)
        assertFalse(noColorRes.stdout.contains("\u001b["), "--no-color must emit zero SGR codes")

        val envNoColorDeps =
            buildDeps(
                homeDir = homeDir,
                mock = mock,
                processRunner = gitRunnerFor(branch = "feature/login"),
                env = mapOf("NO_COLOR" to "1"),
                isStdoutTty = { true },
                terminalWidth = { 75 },
            )
        val envNoColorRes = JnksCommand(envNoColorDeps).test(listOf("run", "list"))
        assertFalse(envNoColorRes.stdout.contains("\u001b["), "NO_COLOR env must disable SGR codes")

        val pipeDeps = buildDeps(homeDir, mock, processRunner = gitRunnerFor(branch = "feature/login"), isStdoutTty = { false })
        val pipeRes = JnksCommand(pipeDeps).test(listOf("run", "list"))
        assertFalse(pipeRes.stdout.contains("\u001b["), "Non-TTY must emit zero SGR codes")
        assertFalse(pipeRes.stdout.contains("..."), "Non-TTY must not truncate titles")

        // 3. Other list commands render aligned headers & sanitize metadata
        assertTrue(JnksCommand(pipeDeps).test(listOf("profile", "list")).stdout.startsWith("DEFAULT"))
        assertTrue(JnksCommand(pipeDeps).test(listOf("job", "list")).stdout.startsWith("ALIAS"))
        assertTrue(JnksCommand(pipeDeps).test(listOf("alias", "list", "-j", "service-a")).stdout.contains("ALIAS"))
        val paramsOut = JnksCommand(pipeDeps).test(listOf("run", "params", "service-a:PR-403#7")).stdout
        assertTrue(paramsOut.startsWith("PARAMETER"))
        assertFalse(paramsOut.contains("\u0007"))
        assertTrue(paramsOut.contains("safe-val"))
        val artOut = JnksCommand(pipeDeps).test(listOf("run", "artifacts", "service-a:PR-403#7")).stdout
        assertTrue(artOut.startsWith("PATH"))
        assertTrue(artOut.contains("reports/out.txt"))

        // 4. W-B: 60-col TTY truncates long PR title while 200-col TTY renders the full title without truncation.
        val narrow60Deps =
            buildDeps(
                homeDir = homeDir,
                mock = mock,
                processRunner = gitRunnerFor(branch = "feature/login"),
                isStdoutTty = { true },
                terminalWidth = { 60 },
            )
        val narrow60Out = JnksCommand(narrow60Deps).test(listOf("run", "list")).stdout
        assertTrue(narrow60Out.contains("..."), "60-column TTY must truncate long PR title:\n$narrow60Out")
        assertFalse(narrow60Out.contains("exceeds narrow terminal width"), "60-column TTY must not overflow full title:\n$narrow60Out")

        val wide200Deps =
            buildDeps(
                homeDir = homeDir,
                mock = mock,
                processRunner = gitRunnerFor(branch = "feature/login"),
                isStdoutTty = { true },
                terminalWidth = { 200 },
            )
        val wide200Out = JnksCommand(wide200Deps).test(listOf("run", "list")).stdout
        assertFalse(wide200Out.contains("..."), "200-column TTY must NOT truncate title:\n$wide200Out")
        assertTrue(wide200Out.contains("exceeds narrow terminal width"), "200-column TTY must render full title:\n$wide200Out")

        // 5. Low 9: empty NO_COLOR="" does NOT disable TTY color (per no-color.org); non-empty NO_COLOR=1 does.
        val emptyNoColorDeps =
            buildDeps(
                homeDir = homeDir,
                mock = mock,
                processRunner = gitRunnerFor(branch = "feature/login"),
                env = mapOf("NO_COLOR" to ""),
                isStdoutTty = { true },
                terminalWidth = { 200 },
            )
        val emptyNoColorOut = JnksCommand(emptyNoColorDeps).test(listOf("run", "list")).stdout
        assertTrue(emptyNoColorOut.contains("\u001b[32msuccess\u001b[0m"), "Empty NO_COLOR must not disable color:\n$emptyNoColorOut")
    }

    @Test
    @Spec("CLI-02", "IO-01")
    fun `machine JSON output preserves U+0085, U+2028, and U+2029 without Mordant line-separator corruption`(
        @TempDir homeDir: Path,
    ) {
        val trickyTitle = "Line\u0085Next\u2028LineSep\u2029ParaSep"
        val mock =
            givenJenkins {
                job("Platform/CI-Service-A") {
                    child("PR-409") {
                        changeRequest(
                            id = "409",
                            sourceBranch = "feature/login",
                            targetBranch = "main",
                            title = trickyTitle,
                            provider = "github",
                        )
                        run(9, result = RunStatus.SUCCESS, user = "jdoe") {
                            paramValue("NOTE", trickyTitle)
                        }
                    }
                }
            }
        seedM2Profile(homeDir, mock.baseUrl)
        val deps = buildDeps(homeDir, mock, processRunner = gitRunnerFor(branch = "feature/login"))

        val listRes = JnksCommand(deps).test(listOf("run", "list", "--json"))
        assertEquals(0, listRes.statusCode, "stderr=${listRes.stderr}")
        assertFalse(listRes.stdout.contains("\u0085"), "U+0085 must be JSON-escaped")
        assertFalse(listRes.stdout.contains("\u2028"), "U+2028 must be JSON-escaped")
        assertFalse(listRes.stdout.contains("\u2029"), "U+2029 must be JSON-escaped")
        val decodedList = JsonCodec.decode(RunListJson.serializer(), listRes.stdout)
        assertEquals(trickyTitle, decodedList.runs.single().title)

        val paramsRes = JnksCommand(deps).test(listOf("run", "params", "service-a:PR-409#9", "--json"))
        assertEquals(0, paramsRes.statusCode, "stderr=${paramsRes.stderr}")
        val decodedParams = JsonCodec.decode(RunParamsJson.serializer(), paramsRes.stdout)
        assertEquals(trickyTitle, decodedParams.parameters["NOTE"])
    }

    @Test
    @Spec("IO-02")
    fun `run download skips unsafe artifact path in the middle, downloads the rest, and exits 0`(
        @TempDir homeDir: Path,
    ) {
        val mock =
            givenJenkins {
                job("Platform/CI-Service-A") {
                    run(14, result = RunStatus.SUCCESS) {
                        artifact("first.txt", "alpha")
                        artifact(".git/config", "evil-git")
                        artifact("last.txt", "omega")
                    }
                }
            }
        seedM2Profile(homeDir, mock.baseUrl)
        val deps = buildDeps(homeDir, mock)
        val outDir = homeDir.resolve("dl-out")

        val res = JnksCommand(deps).test(listOf("run", "download", "service-a#14", "-o", outDir.toString(), "--json"))
        assertEquals(0, res.statusCode, "stderr=${res.stderr}")
        val json = JsonCodec.decode(RunDownloadJson.serializer(), res.stdout)
        assertEquals(listOf("first.txt", "last.txt"), json.files.map { it.relativePath })
        assertEquals(listOf(".git/config"), json.skippedArtifacts)
        assertTrue(res.stderr.contains(".git/config"))
        assertEquals("alpha", Files.readString(outDir.resolve("first.txt")))
        assertEquals("omega", Files.readString(outDir.resolve("last.txt")))
        assertFalse(Files.exists(outDir.resolve(".git/config")))
    }

    @Test
    @Spec("IO-04", "COMMANDS-07", "CLI-01")
    fun `run start --save refuses file-child pre-POST with exit 10 and multi-run watch continues on unwritable save folder`(
        @TempDir homeDir: Path,
    ) {
        val mock =
            givenJenkins {
                job("Platform/CI-Service-A") {
                    child("feature/login") {
                        param("TEST_FILTER", default = "ALL")
                        run(41, result = RunStatus.RUNNING, user = "jdoe")
                    }
                    child("feature/other") {
                        run(42, result = RunStatus.RUNNING, user = "jdoe")
                    }
                }
            }
        seedM2Profile(homeDir, mock.baseUrl)
        val deps = buildDeps(homeDir, mock, processRunner = gitRunnerFor(branch = "feature/login"))

        // 1. --save <regular-file>/sub exits 10 BEFORE any trigger POST
        val regularFile = Files.writeString(homeDir.resolve("not-a-dir"), "x")
        val badSaveRc =
            executeWithExitTrap(
                JnksCommand(deps),
                arrayOf("run", "start", "service-a:feature/login", "--save", regularFile.resolve("sub").toString()),
            )
        assertEquals(ExitCode.USAGE_OR_VALIDATION.code, badSaveRc)
        assertTrue(mock.recordedRequests.none { it.method == "POST" })

        // 2. Multi-run watch with unwritable save root catches save errors per run, lets BOTH runs finish,
        //    prints JSON with real statuses + save_error, and exits 15.
        val multiMock =
            givenJenkins {
                queueItem(911L, "Platform/CI-Service-A", child = "feature/login", executableNumber = null, user = "jdoe")
                queueItem(912L, "Platform/CI-Service-A", child = "feature/other", executableNumber = null, user = "jdoe")
                job("Platform/CI-Service-A") {
                    child("feature/login") { run(41, result = RunStatus.SUCCESS, user = "jdoe") { consoleText("ok 41\n") } }
                    child("feature/other") { run(42, result = RunStatus.FAILURE, user = "jdoe") { consoleText("fail 42\n") } }
                }
                rawEndpoint(
                    "/queue/item/911/api/json",
                    """{"id":911,"cancelled":false,"task":{"name":"feature/login","url":"https://jenkins.example.com/job/Platform/job/CI-Service-A/job/feature%252Flogin/"},"executable":{"number":41}}""",
                )
                rawEndpoint(
                    "/queue/item/912/api/json",
                    """{"id":912,"cancelled":false,"task":{"name":"feature/other","url":"https://jenkins.example.com/job/Platform/job/CI-Service-A/job/feature%252Fother/"},"executable":{"number":42}}""",
                )
            }
        val multiDeps = buildDeps(homeDir, multiMock, processRunner = gitRunnerFor(branch = "feature/login"))
        val readOnlyRoot = Files.createDirectories(homeDir.resolve("readonly-multi-root"))
        readOnlyRoot.toFile().setWritable(false)
        try {
            if (!Files.isWritable(readOnlyRoot)) {
                val res =
                    JnksCommand(multiDeps).test(
                        listOf("run", "watch", "--save", readOnlyRoot.toString(), "--json"),
                    )
                assertEquals(ExitCode.RUNTIME_ERROR.code, res.statusCode, "stderr=${res.stderr}")
                val watchJson = JsonCodec.decode(RunWatchJson.serializer(), res.stdout)
                assertEquals(2, watchJson.results.size, "Both runs in multi-run watch must complete")
                val byId = watchJson.results.associateBy { it.runId }
                assertEquals(RunStatus.SUCCESS, byId.getValue("service-a:feature/login#41").status)
                assertNotNull(byId.getValue("service-a:feature/login#41").saveError)
                assertEquals(RunStatus.FAILURE, byId.getValue("service-a:feature/other#42").status)
                assertNotNull(byId.getValue("service-a:feature/other#42").saveError)
            }
        } finally {
            readOnlyRoot.toFile().setWritable(true)
        }
    }
}

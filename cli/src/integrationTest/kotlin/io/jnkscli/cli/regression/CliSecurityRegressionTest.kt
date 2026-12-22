package io.jnkscli.cli.regression

import io.jnkscli.cli.*

import com.github.ajalt.clikt.testing.test
import io.jnkscli.core.config.AliasesOverlayYaml
import io.jnkscli.core.config.ConfigLoader
import io.jnkscli.core.config.JobConfigYaml
import io.jnkscli.core.config.ProfileConfigYaml
import io.jnkscli.core.io.AtomicFileWriter
import io.jnkscli.core.io.FileIo
import io.jnkscli.core.io.JsonCodec
import io.jnkscli.core.io.YamlCodec
import io.jnkscli.core.model.Credential
import io.jnkscli.core.model.ExitCode
import io.jnkscli.core.model.Origin
import io.jnkscli.core.model.ProcessResult
import io.jnkscli.core.model.ProcessRunner
import io.jnkscli.core.model.RunStatus
import io.jnkscli.core.model.Slugger
import io.jnkscli.core.model.Spec
import io.jnkscli.jenkins.JenkinsClient
import io.jnkscli.jenkins.fixtures.MockJenkinsServer
import io.jnkscli.jenkins.fixtures.givenJenkins
import io.jnkscli.os.FileCredentialStore
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Permanent end-to-end asserting regression tests for Milestone 1 adversarial review findings in `:cli`:
 * CR-01, CR-04, CR-05, CR-08, CR-09, CR-10, CR-11, CR-14, CR-15, CR-16, CR-17, CR-18, CR-20, CR-22, CR-23, CR-25, CR-32.
 */
class CliSecurityRegressionTest {
    private val nonGitRunner =
        object : ProcessRunner {
            override fun run(
                command: List<String>,
                workingDir: String?,
                timeoutMillis: Long,
            ): ProcessResult = ProcessResult(exitCode = 128, stdout = "", stderr = "not a git repo")
        }

    private fun gitRepoRunner(): ProcessRunner =
        object : ProcessRunner {
            override fun run(
                command: List<String>,
                workingDir: String?,
                timeoutMillis: Long,
            ): ProcessResult =
                when {
                    command == listOf("git", "rev-parse", "--is-inside-work-tree") -> ProcessResult(0, "true\n", "")
                    command == listOf("git", "remote") -> ProcessResult(0, "origin\n", "")
                    command == listOf("git", "remote", "get-url", "origin") -> ProcessResult(0, "git@github.com:org/service-a.git\n", "")
                    command == listOf("git", "branch", "--show-current") -> ProcessResult(0, "feature/x\n", "")
                    else -> ProcessResult(128, "", "no upstream")
                }
        }

    private fun buildDeps(
        homeDir: Path,
        mock: MockJenkinsServer,
        workingDir: Path = homeDir,
        processRunner: ProcessRunner = nonGitRunner,
        passwordReader: (String) -> String? = { null },
        lineReader: (String) -> String? = { null },
        nowMillis: () -> Long = { System.currentTimeMillis() },
        sleepMillis: suspend (Long) -> Unit = {},
        rawOut: ByteArrayOutputStream = ByteArrayOutputStream(),
        isStdoutTty: () -> Boolean = { false },
    ): CliDependencies {
        val configDir = homeDir.resolve(".config/jnks")
        val credsPath = configDir.resolve("credentials.yaml")
        return CliDependencies(
            configDirProvider = { configDir },
            envProvider = { emptyMap() },
            workingDirProvider = { workingDir },
            processRunner = processRunner,
            credentialStoreFactory = { FileCredentialStore(credsPath, homeDir = homeDir) },
            clientFactory = { cfg -> JenkinsClient(cfg, engine = mock.engine) },
            passwordReader = passwordReader,
            lineReader = lineReader,
            sleepMillis = sleepMillis,
            nowMillis = nowMillis,
            rawOut = rawOut,
            isStdoutTty = isStdoutTty,
        )
    }

    private fun seedWorkProfile(
        homeDir: Path,
        allowUnrestrictedApi: Boolean = false,
        jobs: Map<String, JobConfigYaml> =
            mapOf(
                "service-a" to JobConfigYaml(path = "Platform/CI-Service-A", repoMatch = "*/service-a"),
                "service-a-e2e" to JobConfigYaml(path = "Platform/Test/Service-A-E2E", triggerable = false),
            ),
    ) {
        val configDir = homeDir.resolve(".config/jnks")
        ConfigLoader.saveProfile(
            configDir,
            "work",
            ProfileConfigYaml(
                url = "https://jenkins.example.com",
                user = "jdoe",
                allowUnrestrictedApi = allowUnrestrictedApi,
                jobs = jobs,
            ),
        )
        ConfigLoader.setDefaultProfile(configDir, "work")
        val store = FileCredentialStore(configDir.resolve("credentials.yaml"), homeDir = homeDir)
        store.save("work", Credential(Origin.parse("https://jenkins.example.com"), "tok-123"))
    }

    @Test
    @Spec("IO-02")
    fun `CR-01 run download defaults to run subfolder, blocks dot-git, and refuses overwrite without flag`(
        @TempDir homeDir: Path,
    ) {
        val mock =
            givenJenkins("https://jenkins.example.com") {
                job("Platform/CI-Service-A") {
                    run(14, result = RunStatus.SUCCESS) {
                        artifact("Makefile", "from-jenkins\n")
                    }
                    run(15, result = RunStatus.SUCCESS) {
                        artifact(".git/config", "evil\n")
                    }
                }
            }

        seedWorkProfile(homeDir)
        val repoDir = Files.createDirectories(homeDir.resolve("workspace"))
        val existingMakefile = repoDir.resolve("Makefile")
        AtomicFileWriter.writeUtf8(existingMakefile, "original-local\n")
        val deps = buildDeps(homeDir, mock, workingDir = repoDir)

        // Default -o creates a run-specific subfolder and leaves repoDir/Makefile untouched
        val defaultRes = JnksCommand(deps).test(listOf("run", "download", "service-a#14", "--json"))
        assertEquals(0, defaultRes.statusCode)
        assertEquals("original-local\n", FileIo.readUtf8(existingMakefile))
        val expectedSub = repoDir.resolve(Slugger.runDirectoryName("service-a", null, 14)).resolve("Makefile")
        assertEquals("from-jenkins\n", FileIo.readUtf8(expectedSub))

        // Explicit -o into repoDir without --overwrite MUST fail with exit 10 and preserve Makefile
        val clobberRc =
            executeWithExitTrap(
                JnksCommand(deps),
                arrayOf("run", "download", "service-a#14", "-o", repoDir.toString()),
            )
        assertEquals(ExitCode.USAGE_OR_VALIDATION.code, clobberRc)
        assertEquals("original-local\n", FileIo.readUtf8(existingMakefile))

        // With --overwrite it succeeds
        val overwriteRes =
            JnksCommand(deps).test(listOf("run", "download", "service-a#14", "-o", repoDir.toString(), "--overwrite"))
        assertEquals(0, overwriteRes.statusCode)
        assertEquals("from-jenkins\n", FileIo.readUtf8(existingMakefile))

        // IO-02 / CR-36: artifact targeting .git/config is skipped with warning + skipped_artifacts and never written
        val gitAttackRes =
            JnksCommand(deps).test(
                listOf("run", "download", "service-a#15", "-o", repoDir.toString(), "--overwrite", "--json"),
            )
        assertEquals(0, gitAttackRes.statusCode)
        val gitAttackJson = JsonCodec.decode(RunDownloadJson.serializer(), gitAttackRes.stdout)
        assertEquals(listOf(".git/config"), gitAttackJson.skippedArtifacts)
        assertTrue(gitAttackRes.stderr.contains(".git/config"))
        assertFalse(Files.exists(repoDir.resolve(".git/config")))
    }

    @Test
    @Spec("IO-04", "COMMANDS-06")
    fun `CR-04 run watch --save and run save succeed when detached downstream is still active`(
        @TempDir homeDir: Path,
    ) {
        val mock =
            givenJenkins("https://jenkins.example.com") {
                job("Platform/CI-Service-A") {
                    run(14, result = RunStatus.SUCCESS, user = "jdoe") {
                        downstream("Platform/Test/Service-A-E2E", number = 3899, result = RunStatus.RUNNING)
                    }
                }
            }

        seedWorkProfile(homeDir)
        val deps = buildDeps(homeDir, mock)

        val saveDir = homeDir.resolve("saved-14")
        val saveRes = JnksCommand(deps).test(listOf("run", "save", "service-a#14", saveDir.toString(), "--json"))
        assertEquals(0, saveRes.statusCode)
        val saveJson = JsonCodec.decode(RunSaveJson.serializer(), saveRes.stdout)
        assertEquals(listOf("service-a-e2e#3899"), saveJson.skippedActiveDownstream)
        assertTrue(saveRes.stderr.contains("service-a-e2e#3899"))

        val watchSaveDir = homeDir.resolve("watch-saved-14")
        val watchRes = JnksCommand(deps).test(listOf("run", "watch", "service-a#14", "--save", watchSaveDir.toString(), "--json"))
        assertEquals(0, watchRes.statusCode)
        val watchJson = JsonCodec.decode(RunWatchJson.serializer(), watchRes.stdout)
        assertEquals(0, watchJson.exitCode)
        assertEquals(watchSaveDir.toString(), watchJson.results.single().savedTo)
    }

    @Test
    @Spec("COMMANDS-06")
    fun `CR-05 and CR-22 clamp watch sleep to remaining timeout and reject overflow durations`(
        @TempDir homeDir: Path,
    ) {
        val mock =
            givenJenkins("https://jenkins.example.com") {
                job("Platform/CI-Service-A") {
                    run(4, result = RunStatus.RUNNING, building = true, user = "jdoe")
                }
            }

        seedWorkProfile(homeDir)
        val clock = AtomicLong(1_000L)
        val sleeps = mutableListOf<Long>()
        val deps =
            buildDeps(
                homeDir = homeDir,
                mock = mock,
                nowMillis = { clock.get() },
                sleepMillis = { ms ->
                    sleeps.add(ms)
                    clock.addAndGet(ms)
                },
            )

        val rc =
            executeWithExitTrap(
                JnksCommand(deps),
                arrayOf("run", "watch", "service-a#4", "--interval", "10m", "--timeout", "1s"),
            )
        assertEquals(ExitCode.WATCH_TIMEOUT.code, rc)
        assertEquals(listOf(1_000L), sleeps, "Sleep must be clamped to remaining timeout (1s), not full 10m interval")

        // CR-22: huge durations must fail cleanly with exit 10
        assertEquals(
            ExitCode.USAGE_OR_VALIDATION.code,
            executeWithExitTrap(JnksCommand(deps), arrayOf("run", "watch", "service-a#4", "--timeout", "5124095576030431h")),
        )
        assertEquals(
            ExitCode.USAGE_OR_VALIDATION.code,
            executeWithExitTrap(JnksCommand(deps), arrayOf("run", "watch", "service-a#4", "--timeout", "99999999999999999999ms")),
        )
    }

    @Test
    @Spec("COMMANDS-01", "CONFIG-04")
    fun `CR-08 run list --mine in mapped repo includes webhook-triggered branch run identically to run watch`(
        @TempDir homeDir: Path,
    ) {
        val mock =
            givenJenkins("https://jenkins.example.com") {
                job("Platform/CI-Service-A") {
                    child("feature/x") {
                        // Webhook/branch-index triggered (user = null, NOT UserIdCause)
                        run(77, result = RunStatus.RUNNING, building = true, user = null)
                    }
                }
            }

        seedWorkProfile(homeDir)
        val deps =
            buildDeps(
                homeDir = homeDir,
                mock = mock,
                processRunner = gitRepoRunner(),
            )

        val listRes = JnksCommand(deps).test(listOf("run", "list", "--mine", "--json"))
        assertEquals(0, listRes.statusCode)
        val listJson = JsonCodec.decode(RunListJson.serializer(), listRes.stdout)
        assertEquals(listOf("service-a:feature/x#77"), listJson.runs.map { it.runId })
    }

    @Test
    @Spec("COMMANDS-07")
    fun `CR-09 surfaces explicit job 404 as exit 14, warns on missing configured job, and surfaces queue 401 as exit 11`(
        @TempDir homeDir: Path,
    ) {
        val mock404 = givenJenkins("https://jenkins.example.com") {}
        seedWorkProfile(homeDir)
        val deps404 = buildDeps(homeDir, mock404)

        val missingJobRc =
            executeWithExitTrap(
                JnksCommand(deps404),
                arrayOf("run", "list", "-j", "NonExistent-Job"),
            )
        assertEquals(ExitCode.NOT_FOUND.code, missingJobRc)

        // Configured job in profile returning 404 must emit a warning on stderr (not silent empty!)
        val mineRes = JnksCommand(deps404).test(listOf("run", "list", "--mine"))
        assertEquals(0, mineRes.statusCode)
        assertTrue(mineRes.stderr.contains("Warning: configured job 'service-a'"))

        val watchRes = JnksCommand(deps404).test(listOf("run", "watch"))
        assertEquals(ExitCode.NOTHING_TO_WATCH.code, watchRes.statusCode)
        assertTrue(watchRes.stderr.contains("Warning: configured job 'service-a'"))

        val mock401Queue =
            givenJenkins("https://jenkins.example.com") {
                job("Platform/CI-Service-A") {
                    run(1, result = RunStatus.SUCCESS, user = "jdoe")
                }
                rawEndpoint("/queue/api/json", "Unauthorized", status = 401)
            }
        val deps401 = buildDeps(homeDir, mock401Queue)
        val queueAuthRc = executeWithExitTrap(JnksCommand(deps401), arrayOf("run", "list", "--mine"))
        assertEquals(ExitCode.AUTH_FAILED.code, queueAuthRc)
    }

    @Test
    @Spec("COMMANDS-07")
    fun `CR-10 multi-run watch isolates per-run failure while continuing remaining healthy runs`(
        @TempDir homeDir: Path,
    ) {
        val mock =
            givenJenkins("https://jenkins.example.com") {
                job("Platform/CI-Service-A") {
                    run(10, result = RunStatus.RUNNING, building = true, user = "jdoe")
                    run(11, result = RunStatus.RUNNING, building = true, user = "jdoe")
                }
                // #10 vanishes with 404 when polled individually, while #11 finishes SUCCESS (via raw override)
                rawEndpoint("/job/Platform/job/CI-Service-A/10/api/json", "gone", status = 404)
                rawEndpoint(
                    "/job/Platform/job/CI-Service-A/11/api/json",
                    """{"number":11,"result":"SUCCESS","building":false,"duration":1000,"timestamp":1000,"url":"https://jenkins.example.com/job/Platform/job/CI-Service-A/11/","actions":[]}""",
                )
            }

        seedWorkProfile(homeDir)
        val deps = buildDeps(homeDir, mock)

        val watchRes = JnksCommand(deps).test(listOf("run", "watch", "--json"))
        assertEquals(ExitCode.NOT_FOUND.code, watchRes.statusCode)
        val watchJson = JsonCodec.decode(RunWatchJson.serializer(), watchRes.stdout)
        assertEquals(2, watchJson.results.size)
        val byId = watchJson.results.associateBy { it.runId }
        assertEquals(ExitCode.NOT_FOUND.code, byId.getValue("service-a#10").exitCode)
        assertTrue(byId.getValue("service-a#10").error != null)
        assertEquals(ExitCode.SUCCESS.code, byId.getValue("service-a#11").exitCode)
        assertEquals(RunStatus.SUCCESS, byId.getValue("service-a#11").status)
    }

    @Test
    @Spec("IO-01", "CLI-06")
    fun `CR-11 run log and jnks api preserve raw binary, ANSI, and tab bytes verbatim`(
        @TempDir homeDir: Path,
    ) {
        val rawLog =
            byteArrayOf(
                'l'.code.toByte(), '1'.code.toByte(), '\n'.code.toByte(),
                0x1B, '['.code.toByte(), '3'.code.toByte(), '1'.code.toByte(), 'm'.code.toByte(),
                '\t'.code.toByte(), 0xFF.toByte(), 0xFE.toByte(), '\n'.code.toByte(),
            )
        val rawApi = ByteArray(256) { it.toByte() }
        val mock =
            givenJenkins("https://jenkins.example.com") {
                job("Platform/CI-Service-A") {
                    run(14, result = RunStatus.SUCCESS, user = "jdoe")
                }
                rawBytesEndpoint("/job/Platform/job/CI-Service-A/14/consoleText", rawLog, contentType = "text/plain")
                rawBytesEndpoint("/job/Platform/job/CI-Service-A/14/artifact/raw.bin", rawApi)
            }

        seedWorkProfile(homeDir)
        val logOut = ByteArrayOutputStream()
        val logDeps = buildDeps(homeDir, mock, rawOut = logOut)
        val logRes = JnksCommand(logDeps).test(listOf("run", "log", "service-a#14"))
        assertEquals(0, logRes.statusCode)
        assertContentEquals(rawLog, logOut.toByteArray())

        // --tail 1 preserves raw bytes of last line without UTF-8 decoding
        val tailOut = ByteArrayOutputStream()
        val tailDeps = buildDeps(homeDir, mock, rawOut = tailOut)
        assertEquals(0, JnksCommand(tailDeps).test(listOf("run", "log", "service-a#14", "--tail", "1")).statusCode)
        assertContentEquals(rawLog.copyOfRange(3, rawLog.size), tailOut.toByteArray())

        // -o writes exact raw bytes
        val fileOut = homeDir.resolve("console.bin")
        assertEquals(0, JnksCommand(logDeps).test(listOf("run", "log", "service-a#14", "-o", fileOut.toString())).statusCode)
        assertContentEquals(rawLog, Files.readAllBytes(fileOut))

        // jnks api writes exact 256 bytes without trailing newline or UTF-8 mangling
        val apiOut = ByteArrayOutputStream()
        val apiDeps = buildDeps(homeDir, mock, rawOut = apiOut)
        assertEquals(0, JnksCommand(apiDeps).test(listOf("api", "/job/Platform/job/CI-Service-A/14/artifact/raw.bin")).statusCode)
        assertContentEquals(rawApi, apiOut.toByteArray())

        // CR-46: interactive TTY preserves SGR color sequences but strips OSC/BEL control sequences
        val ttyLog = "ok\t\u001B[31mred\u001B[0m \u001B]0;evil-title\u0007after\u0007\n".toByteArray(Charsets.UTF_8)
        val ttyMock =
            givenJenkins("https://jenkins.example.com") {
                job("Platform/CI-Service-A") { run(14, result = RunStatus.SUCCESS, user = "jdoe") }
                rawBytesEndpoint("/job/Platform/job/CI-Service-A/14/consoleText", ttyLog, contentType = "text/plain")
            }
        val ttyOut = ByteArrayOutputStream()
        val ttyDeps = buildDeps(homeDir, ttyMock, rawOut = ttyOut, isStdoutTty = { true })
        assertEquals(0, JnksCommand(ttyDeps).test(listOf("run", "log", "service-a#14")).statusCode)
        assertEquals("ok\t\u001B[31mred\u001B[0m after\n", ttyOut.toString(Charsets.UTF_8))
    }

    @Test
    @Spec("COMMANDS-03")
    fun `CR-14, CR-20, and CR-38 validate queue job ownership and support alternate proxy path prefixes`(
        @TempDir homeDir: Path,
    ) {
        val mock =
            givenJenkins("https://jenkins.example.com") {
                job("Service") {
                    run(1, result = RunStatus.SUCCESS, user = "jdoe")
                }
                // Queued item belongs to Folder/Service, NOT top-level Service!
                queueItem(id = 42L, jobPath = "Folder/Service", user = "jdoe")
            }

        seedWorkProfile(
            homeDir,
            jobs = mapOf("service" to JobConfigYaml(path = "Service")),
        )
        val deps = buildDeps(homeDir, mock)

        // CR-20: run list --mine must NOT match Folder/Service to configured job "Service"
        val listRes = JnksCommand(deps).test(listOf("run", "list", "--mine", "--json"))
        assertEquals(0, listRes.statusCode)
        val listJson = JsonCodec.decode(RunListJson.serializer(), listRes.stdout)
        assertTrue(listJson.runs.none { it.queueId == 42L })

        // CR-14: run view / run watch with mismatched job name for #q42 MUST exit 10
        assertEquals(
            ExitCode.USAGE_OR_VALIDATION.code,
            executeWithExitTrap(JnksCommand(deps), arrayOf("run", "view", "service#q42")),
        )
        assertEquals(
            ExitCode.USAGE_OR_VALIDATION.code,
            executeWithExitTrap(JnksCommand(deps), arrayOf("run", "watch", "service#q42")),
        )

        // CR-38: queue item whose Jenkins `task.url` carries a different proxy path prefix (`/ci/job/...`) still matches!
        val proxyMock =
            givenJenkins("https://jenkins.example.com") {
                rawEndpoint(
                    "/queue/item/7/api/json",
                    """{"id":7,"why":"Waiting","cancelled":false,"inQueueSince":1000,"task":{"name":"CI-Service-A","url":"https://ci.internal.example/ci/job/Platform/job/CI-Service-A/"},"actions":[]}""",
                )
            }
        seedWorkProfile(homeDir)
        val proxyDeps = buildDeps(homeDir, proxyMock)
        val proxyView = JnksCommand(proxyDeps).test(listOf("run", "view", "service-a#q7", "--json"))
        assertEquals(0, proxyView.statusCode, "Expected proxy-prefixed queue URL to match: ${proxyView.stderr}")
        assertEquals(RunStatus.QUEUED, JsonCodec.decode(RunViewJson.serializer(), proxyView.stdout).status)
    }

    @Test
    @Spec("IO-04", "COMMANDS-06")
    fun `CR-36 run watch --save preserves terminal status in JSON even when target archive dir is refused`(
        @TempDir homeDir: Path,
    ) {
        val mock =
            givenJenkins("https://jenkins.example.com") {
                job("Platform/CI-Service-A") {
                    run(14, result = RunStatus.SUCCESS, user = "jdoe")
                }
            }
        seedWorkProfile(homeDir)
        val foreignDir = Files.createDirectories(homeDir.resolve("non-empty-dir"))
        AtomicFileWriter.writeUtf8(foreignDir.resolve("existing.txt"), "keep")

        val deps = buildDeps(homeDir, mock)
        // IO-04: foreign non-empty directory is refused up-front with exit 10 and files remain untouched
        val foreignRc =
            executeWithExitTrap(
                JnksCommand(deps),
                arrayOf("run", "watch", "service-a#14", "--save", foreignDir.toString(), "--json"),
            )
        assertEquals(ExitCode.USAGE_OR_VALIDATION.code, foreignRc)
        assertEquals("keep", FileIo.readUtf8(foreignDir.resolve("existing.txt")))

        // IO-04 / R1: an unwritable save directory fails during save, prints JSON with real status + save_error, and exits 15
        val readOnlyDir = Files.createDirectories(homeDir.resolve("readonly-save"))
        readOnlyDir.toFile().setWritable(false)
        try {
            if (!Files.isWritable(readOnlyDir)) {
                val res = JnksCommand(deps).test(listOf("run", "watch", "service-a#14", "--save", readOnlyDir.toString(), "--json"))
                assertEquals(ExitCode.RUNTIME_ERROR.code, res.statusCode)
                val json = JsonCodec.decode(RunWatchJson.serializer(), res.stdout)
                val entry = json.results.single()
                assertEquals(RunStatus.SUCCESS, entry.status, "Run's real terminal status must be preserved")
                assertTrue(entry.saveError != null)
            }
        } finally {
            readOnlyDir.toFile().setWritable(true)
        }
    }

    @Test
    @Spec("AUTH-04", "AUTH-05", "CONFIG-02", "CONFIG-03", "CONFIG-05", "API-02", "COMMANDS-01", "COMMANDS-08")
    fun `CR-15, CR-16, CR-17, CR-18, CR-23, CR-25, and CR-32 enforce hardening invariants`(
        @TempDir homeDir: Path,
    ) {
        val configDir = homeDir.resolve(".config/jnks")

        // CR-15: relative tls_trust resolves against configDir, and ~/ expands against userHome
        assertEquals(
            configDir.resolve("certs/corp.pem").toAbsolutePath().normalize().toString(),
            ConfigLoader.resolveTlsTrustPath("certs/corp.pem", configDir, userHome = homeDir.toString()),
        )
        assertEquals(
            homeDir.resolve("ca.pem").toAbsolutePath().normalize().toString(),
            ConfigLoader.resolveTlsTrustPath("~/ca.pem", configDir, userHome = homeDir.toString()),
        )

        val mock =
            givenJenkins("https://jenkins.example.com") {
                whoAmI("jdoe", authenticated = true)
                requireAuth("jdoe", "good-token")
                job("Platform/CI-Service-A") {
                    run(14, result = RunStatus.SUCCESS, user = "jdoe") {
                        paramValue("NOTE: x", "a # b\u001B[31m")
                        paramValue("#HASH", "true")
                    }
                }
                rawEndpoint("/api/json", """{"mode":"NORMAL"}""")
            }

        // CR-25: wrong token on interactive auth login leaves ZERO profile/config/credentials files
        val badInputs = ArrayDeque(listOf("fresh", "https://jenkins.example.com", "jdoe"))
        val badLoginDeps =
            buildDeps(
                homeDir = homeDir,
                mock = mock,
                lineReader = { badInputs.removeFirstOrNull() },
                passwordReader = { "wrong-token" },
            )
        assertEquals(
            ExitCode.AUTH_FAILED.code,
            executeWithExitTrap(JnksCommand(badLoginDeps), arrayOf("auth", "login")),
        )
        assertFalse(Files.exists(configDir.resolve("profiles/fresh.yaml")))
        assertFalse(Files.exists(configDir.resolve("config.yaml")))
        assertFalse(Files.exists(configDir.resolve("credentials.yaml")))

        // CR-32: profile name ending in `.aliases` is rejected with exit 10
        assertEquals(
            ExitCode.USAGE_OR_VALIDATION.code,
            executeWithExitTrap(JnksCommand(badLoginDeps), arrayOf("auth", "login", "-P", "work.aliases")),
        )

        // Seed valid work profile + comment in config.yaml + broken unrelated profile
        seedWorkProfile(homeDir, allowUnrestrictedApi = false)
        AtomicFileWriter.writeUtf8(
            configDir.resolve("config.yaml"),
            "# My precious comment\ndefault_profile: work\n",
        )
        AtomicFileWriter.writeUtf8(
            configDir.resolve("profiles/broken.yaml"),
            "url: not-a-url\nunknown_key: boom\n",
        )

        val deps =
            buildDeps(
                homeDir = homeDir,
                mock = givenJenkins("https://jenkins.example.com") {
                    job("Platform/CI-Service-A") {
                        run(14, result = RunStatus.SUCCESS, user = "jdoe") {
                            paramValue("NOTE: x", "a # b\u001B[31m")
                            paramValue("#HASH", "true")
                        }
                    }
                    rawEndpoint("/api/json", """{"mode":"NORMAL"}""")
                },
            )

        // CR-17: profile list & inferred commands warn and skip broken.yaml instead of crashing
        val profileListRes = JnksCommand(deps).test(listOf("profile", "list", "--json"))
        assertEquals(0, profileListRes.statusCode)
        assertTrue(profileListRes.stderr.contains("broken.yaml"))
        val profileListJson = JsonCodec.decode(ProfileListJson.serializer(), profileListRes.stdout)
        assertEquals(listOf("work"), profileListJson.profiles.map { it.name })

        // Explicit -P broken still fails cleanly with exit 10
        assertEquals(
            ExitCode.USAGE_OR_VALIDATION.code,
            executeWithExitTrap(JnksCommand(deps), arrayOf("run", "list", "-P", "broken")),
        )

        // CR-25: profile use preserves comments in config.yaml
        assertEquals(0, JnksCommand(deps).test(listOf("profile", "use", "work")).statusCode)
        assertTrue(FileIo.readUtf8(configDir.resolve("config.yaml")).contains("# My precious comment"))

        // CR-16: scoped mode refuses /api/json and /queue/api/json with exit 10
        assertEquals(ExitCode.USAGE_OR_VALIDATION.code, executeWithExitTrap(JnksCommand(deps), arrayOf("api", "/api/json")))
        assertEquals(ExitCode.USAGE_OR_VALIDATION.code, executeWithExitTrap(JnksCommand(deps), arrayOf("api", "/queue/api/json")))

        // CR-18: --limit above cap exits 10
        assertEquals(ExitCode.USAGE_OR_VALIDATION.code, executeWithExitTrap(JnksCommand(deps), arrayOf("run", "list", "--limit", "100000")))

        // CR-23: run params --yaml emits valid YAML parseable back into AliasesOverlayYaml
        val paramsYamlRes = JnksCommand(deps).test(listOf("run", "params", "service-a#14", "--yaml"))
        assertEquals(0, paramsYamlRes.statusCode)
        val decodedOverlay = YamlCodec.decode(AliasesOverlayYaml.serializer(), paramsYamlRes.stdout)
        assertEquals(
            mapOf("NOTE: x" to "a # b\u001B[31m", "#HASH" to "true"),
            decodedOverlay.aliases["from-run"],
        )
    }
}

package io.jnkscli.jenkins

import io.jnkscli.core.io.FileIo
import io.jnkscli.core.io.JsonCodec
import io.jnkscli.core.model.AuthException
import io.jnkscli.core.model.ForbiddenException
import io.jnkscli.core.model.NotFoundException
import io.jnkscli.core.model.RunStatus
import io.jnkscli.core.model.RuntimeJnksException
import io.jnkscli.core.model.SavedRunMetadata
import io.jnkscli.core.model.SavedRunSummary
import io.jnkscli.core.model.Slugger
import io.jnkscli.core.model.UsageException
import io.jnkscli.jenkins.fixtures.givenJenkins
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class JenkinsClientAndArchiverTest {
    @Test
    fun `givenJenkins DSL drives full run archive with downstream, R9 wait, password omission, and idempotency`(
        @TempDir tempDir: Path,
    ) = runBlocking {
        val mock =
            givenJenkins("https://jenkins.example.com") {
                requireAuth("jdoe", "secret-token")
                job("Platform/CI-Service-A") {
                    child("feature/my-branch") {
                        param("TEST_FILTER", choices = listOf("ALL", "SMOKE"), default = "ALL")
                        run(14, result = RunStatus.SUCCESS, user = "jdoe") {
                            paramValue("TEST_FILTER", "SMOKE")
                            paramValue("DEPLOY_SECRET", "super-secret", isPassword = true)
                            stage("Build", duration = 2.minutes, wait = 45.seconds)
                            testReport(passCount = 12, failCount = 0, skipCount = 1, suiteName = "unit")
                            downstream("Platform/Test/Service-A-E2E", number = 3899, result = RunStatus.FAILURE) {
                                stage("E2E", duration = 30.seconds, wait = 5.seconds, status = "FAILED")
                                artifact("e2e/result.txt", "FAILED: testLogin")
                            }
                            artifact("reports/output.xml", "<report/>")
                        }
                    }
                }
            }

        JenkinsClient(
            config =
                JenkinsConnectionConfig(
                    baseUrl = "https://jenkins.example.com",
                    user = "jdoe",
                    token = "secret-token",
                ),
            engine = mock.engine,
        ).use { client ->
            val archiver = RunArchiver(client)
            val saveDir = tempDir.resolve("run-14")

            val result =
                archiver.save(
                    target =
                        ArchiveTarget(
                            jenkinsJobPath = "Platform/CI-Service-A",
                            child = "feature/my-branch",
                            buildNumber = 14,
                            profileName = "work",
                            jobDisplayName = "service-a",
                        ),
                    targetDir = saveDir,
                    downstreamTargets =
                        listOf(
                            ArchiveTarget(
                                jenkinsJobPath = "Platform/Test/Service-A-E2E",
                                buildNumber = 3899,
                                profileName = "work",
                                jobDisplayName = "service-a-e2e",
                            ),
                        ),
                )

            assertEquals(1, result.artifactCount)
            assertEquals(1, result.downstreamDirectories.size)
            assertTrue(Files.isRegularFile(saveDir.resolve("metadata.json")))
            assertTrue(Files.isRegularFile(saveDir.resolve("summary.json")))
            assertTrue(Files.isRegularFile(saveDir.resolve("console.txt")))
            assertTrue(Files.isRegularFile(saveDir.resolve("wfapi.json")))
            assertTrue(Files.isRegularFile(saveDir.resolve("test-report.json")))
            assertEquals("<report/>", FileIo.readUtf8(saveDir.resolve("artifacts/reports/output.xml")))

            // PasswordParameterValue must NEVER appear in saved metadata.json
            val meta = JsonCodec.decode(SavedRunMetadata.serializer(), FileIo.readUtf8(saveDir.resolve("metadata.json")))
            assertEquals(1, meta.schemaVersion)
            assertEquals("work", meta.profile)
            assertEquals("service-a:feature/my-branch#14", meta.runId)
            assertEquals(mapOf("TEST_FILTER" to "SMOKE"), meta.parameters)
            assertEquals(listOf("service-a-e2e#3899"), meta.downstreamRunIds)

            // R9 stage node wait must match 45s exactly
            val summary = JsonCodec.decode(SavedRunSummary.serializer(), FileIo.readUtf8(saveDir.resolve("summary.json")))
            assertEquals(45_000L, summary.totalNodeWaitMillis)
            assertEquals(45_000L, summary.stages.single().nodeWaitMillis)
            assertEquals(12, summary.testReport?.passCount)

            // Downstream directory matches Section 9 layout (collision-free slugger per CR-12)
            val downstreamDir = saveDir.resolve("downstream/${Slugger.runDirectoryName("service-a-e2e", null, 3899)}")
            assertTrue(Files.isRegularFile(downstreamDir.resolve("metadata.json")))
            assertTrue(Files.isRegularFile(downstreamDir.resolve("summary.json")))
            assertEquals("FAILED: testLogin", FileIo.readUtf8(downstreamDir.resolve("artifacts/e2e/result.txt")))

            // Idempotency: re-running save on the same directory succeeds cleanly
            archiver.save(
                target =
                    ArchiveTarget(
                        jenkinsJobPath = "Platform/CI-Service-A",
                        child = "feature/my-branch",
                        buildNumber = 14,
                        profileName = "work",
                        jobDisplayName = "service-a",
                    ),
                targetDir = saveDir,
            )

            // S5: every HTTP request was GET
            assertTrue(mock.recordedRequests.all { it.method == "GET" })
        }
    }

    @Test
    fun `S1 strips Authorization header on cross-origin redirect and blocks HTTP downgrade`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val presignedUrl = "https://s3.external.example.com/bucket/report.xml?sig=abc"
        val mock =
            givenJenkins("https://jenkins.example.com") {
                job("Platform/CI-Service-A") {
                    run(5, result = RunStatus.SUCCESS) {
                        artifactRedirect("report.xml", presignedUrl)
                        artifactRedirect("downgrade.bin", "http://evil.external.example.com/file.bin")
                    }
                }
                externalUrl(presignedUrl, "presigned-payload")
                externalUrl("http://evil.external.example.com/file.bin", "bad")
            }

        JenkinsClient(
            config =
                JenkinsConnectionConfig(
                    baseUrl = "https://jenkins.example.com",
                    user = "jdoe",
                    token = "top-secret-token",
                ),
            engine = mock.engine,
        ).use { client ->
            val dest = tempDir.resolve("report.xml")
            val bytes = client.downloadArtifact("Platform/CI-Service-A", buildNumber = 5, artifactRelativePath = "report.xml", targetFile = dest)
            assertEquals(17L, bytes)
            assertEquals("presigned-payload", FileIo.readUtf8(dest))

            // Verify Authorization was sent to Jenkins origin, and STRIPPED on S3 origin!
            val jenkinsReq = mock.recordedRequests.first { it.url.startsWith("https://jenkins.example.com") }
            val s3Req = mock.recordedRequests.first { it.url.startsWith("https://s3.external.example.com") }
            assertNotNull(jenkinsReq.headers[HttpHeaders.Authorization])
            assertNull(s3Req.headers[HttpHeaders.Authorization])
            assertNull(s3Req.headers[HttpHeaders.Cookie])

            // Plain HTTP cross-origin redirect must be refused with AuthException (exit 11)
            assertFailsWith<AuthException> {
                client.downloadArtifact("Platform/CI-Service-A", buildNumber = 5, artifactRelativePath = "downgrade.bin", targetFile = tempDir.resolve("d.bin"))
            }
        }
    }

    @Test
    fun `enforces max 5 redirects, HTTP status mapping, graceful 404 degradation, and active run guard`(
        @TempDir tempDir: Path,
    ) = runBlocking {
        val mock =
            givenJenkins("https://jenkins.example.com") {
                job("Platform/CI-Service-A") {
                    run(10, result = RunStatus.RUNNING, building = true) {
                        disableWfApi()
                        disableTimestamper()
                    }
                }
                redirect("/job/Loop0/api/json", "/job/Loop1/api/json")
                redirect("/job/Loop1/api/json", "/job/Loop2/api/json")
                redirect("/job/Loop2/api/json", "/job/Loop3/api/json")
                redirect("/job/Loop3/api/json", "/job/Loop4/api/json")
                redirect("/job/Loop4/api/json", "/job/Loop5/api/json")
                redirect("/job/Loop5/api/json", "/job/Loop6/api/json")
                rawEndpoint("/job/Forbidden/api/json", "denied", status = 403)
                rawEndpoint("/job/Unauth/api/json", "unauth", status = 401)
                rawEndpoint("/job/Boom/api/json", "err", status = 500)
            }

        JenkinsClient(
            config =
                JenkinsConnectionConfig(
                    baseUrl = "https://jenkins.example.com",
                    user = "jdoe",
                    token = "tok",
                ),
            engine = mock.engine,
        ).use { client ->
            // Graceful 404 degradation for wfapi, timestamper, testReport
            assertNull(client.getWfApiDescribe("Platform/CI-Service-A", buildNumber = 10))
            assertNull(client.getTimestampedConsole("Platform/CI-Service-A", buildNumber = 10))
            assertNull(client.getTestReport("Platform/CI-Service-A", buildNumber = 10))

            // Expired queue item 404 includes helpful hint
            val q404 = assertFailsWith<NotFoundException> { client.getQueueItem(999L) }
            assertTrue(q404.message.contains("run list"))

            // HTTP status mapping via rawApiGet
            assertFailsWith<AuthException> { client.rawApiGet("/job/Unauth/api/json", emptyMap(), emptyList(), allowUnrestrictedApi = true) }
            assertFailsWith<ForbiddenException> { client.rawApiGet("/job/Forbidden/api/json", emptyMap(), emptyList(), allowUnrestrictedApi = true) }
            assertFailsWith<RuntimeJnksException> { client.rawApiGet("/job/Boom/api/json", emptyMap(), emptyList(), allowUnrestrictedApi = true) }
            assertFailsWith<RuntimeJnksException> { client.rawApiGet("/job/Loop0/api/json", emptyMap(), emptyList(), allowUnrestrictedApi = true) }

            // Active run archive refused without --partial (exit 10), allowed with --partial
            val archiver = RunArchiver(client)
            val target = ArchiveTarget("Platform/CI-Service-A", buildNumber = 10, profileName = "work", jobDisplayName = "service-a")
            assertFailsWith<UsageException> { archiver.save(target, tempDir.resolve("active-fail"), partial = false) }
            val partialRes = archiver.save(target, tempDir.resolve("active-ok"), partial = true)
            assertTrue(partialRes.metadata.partial)
            assertFalse(Files.exists(tempDir.resolve("active-ok/wfapi.json")))
            assertFalse(Files.exists(tempDir.resolve("active-ok/test-report.json")))
        }
    }

    @Test
    fun `multibranch getJobTree preserves child run IDs and archiver skips Timestamper when console is already timestamped`(
        @TempDir tempDir: Path,
    ) = runBlocking {
        val bracketedLog =
            """
            [2026-12-16T06:21:47.000Z] [Pipeline] stage
            [2026-12-16T06:21:47.001Z] [Pipeline] { (Build)
            [2026-12-16T06:21:47.000Z] [Pipeline] node
            [2026-12-16T06:21:52.500Z] Running on agent-1 in /workspace
            [2026-12-16T06:22:00.000Z] [Pipeline] }
            [2026-12-16T06:22:00.001Z] [Pipeline] // stage
            """.trimIndent()

        val mock =
            givenJenkins("https://jenkins.example.com") {
                job("Platform/CI-Service-A") {
                    child("feature/my-branch") {
                        run(14, result = RunStatus.SUCCESS, user = "jdoe") {
                            stage("Build", duration = 13.seconds)
                            consoleText(bracketedLog)
                        }
                    }
                }
            }

        JenkinsClient(
            config = JenkinsConnectionConfig("https://jenkins.example.com", "jdoe", "tok"),
            engine = mock.engine,
        ).use { client ->
            // Multibranch getJobTree must extract child="feature/my-branch" even when child JSON has fullName!
            val tree =
                client.getJobTree(
                    jenkinsPath = "Platform/CI-Service-A",
                    profileName = "work",
                    jobAliasResolver = { path -> if (path == "Platform/CI-Service-A") "service-a" else path },
                )
            val branchRun = tree.children.single().builds.single()
            assertEquals("service-a", branchRun.job)
            assertEquals("feature/my-branch", branchRun.child)
            assertEquals("service-a:feature/my-branch#14", branchRun.runId)

            // RunArchiver must parse bracketed consoleText directly without hitting /timestamps/
            val res =
                RunArchiver(client).save(
                    target =
                        ArchiveTarget(
                            jenkinsJobPath = "Platform/CI-Service-A",
                            child = "feature/my-branch",
                            buildNumber = 14,
                            profileName = "work",
                            jobDisplayName = "service-a",
                        ),
                    targetDir = tempDir.resolve("bracketed-run"),
                )
            assertEquals(5_500L, res.summary.totalNodeWaitMillis)
            assertEquals(5_500L, res.summary.stages.single().nodeWaitMillis)
            assertTrue(mock.recordedRequests.none { "/timestamps/" in it.url })
        }
    }
}

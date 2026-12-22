package io.jnkscli.jenkins.regression

import io.jnkscli.jenkins.*

import io.jnkscli.core.io.AtomicFileWriter
import io.jnkscli.core.io.FileIo
import io.jnkscli.core.io.JsonCodec
import io.jnkscli.core.io.SafePathResolver
import io.jnkscli.core.model.AuthException
import io.jnkscli.core.model.Origin
import io.jnkscli.core.model.RunStatus
import io.jnkscli.core.model.RuntimeJnksException
import io.jnkscli.core.model.SavedRunMetadata
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.UsageException
import io.jnkscli.jenkins.fixtures.givenJenkins
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Permanent asserting regression tests for `:jenkins` & `:core:io` security, streaming, and archive invariants.
 */
class JenkinsSecurityRegressionTest {
    @Test
    @Spec("IO-02", "IO-03")
    fun `SafePathResolver enforces dot-git everywhere, allows legal POSIX names on POSIX, and enforces Windows rules when windowsSafe=true`(
        @TempDir tempDir: Path,
    ) {
        // `.git` is ALWAYS rejected regardless of OS/windowsSafe
        for (alwaysBad in listOf(".git/config", "sub/.GIT/hooks/pre-commit")) {
            assertFailsWith<UsageException> { SafePathResolver.resolveWithin(tempDir, alwaysBad, windowsSafe = false) }
            assertFailsWith<UsageException> { SafePathResolver.resolveWithin(tempDir, alwaysBad, windowsSafe = true) }
        }

        // Legal POSIX artifact names succeed when windowsSafe = false (CR-36)
        if (!SafePathResolver.isWindowsHost()) {
            for (posixOk in listOf("logs/2026-12-17T10:00:00.log", "reports/Test[param 1] <init>.xml", "tools/aux.txt")) {
                val resolved = SafePathResolver.resolveWithin(tempDir, posixOk, windowsSafe = false)
                assertTrue(resolved.startsWith(tempDir.toAbsolutePath().normalize()))
            }
        }

        // Windows reserved names, illegal chars, and trailing dots/spaces rejected when windowsSafe = true (IO-03)
        for (winBad in listOf("COM0", "LPT0.txt", "dir/CON.log", "foo:bar.txt", "bad?.txt", "trailing.", "trailing ")) {
            assertFailsWith<UsageException>("Expected windowsSafe=true to reject '$winBad'") {
                SafePathResolver.resolveWithin(tempDir, winBad, windowsSafe = true)
            }
        }

        // No-clobber guard (IO-02)
        val existing = tempDir.resolve("Makefile")
        AtomicFileWriter.writeUtf8(existing, "original\n")
        assertFailsWith<UsageException> {
            AtomicFileWriter.writeUtf8(existing, "overwritten\n", replaceExisting = false)
        }
        assertEquals("original\n", FileIo.readUtf8(existing))

        AtomicFileWriter.writeUtf8(existing, "updated\n", replaceExisting = true)
        assertEquals("updated\n", FileIo.readUtf8(existing))
    }

    @Test
    @Spec("AUTH-03", "API-01")
    fun `jnks api follows cross-origin redirects for artifacts only`(): Unit = runBlocking {
        val external = "https://storage.example.com/object"
        val jobBase = "/job/artifact/job/CI"
        val mock =
            givenJenkins("https://jenkins.example.com") {
                redirect("$jobBase/5/artifact/report.xml", external)
                redirect("$jobBase/5/consoleText", external)
                redirect("$jobBase/api/json", external)
                externalUrl(external, "payload")
            }
        JenkinsClient(
            config = JenkinsConnectionConfig("https://jenkins.example.com", "jdoe", "secret-token"),
            engine = mock.engine,
        ).use { client ->
            suspend fun get(path: String) = client.rawApiGet(path, emptyMap(), emptyList(), allowUnrestrictedApi = true)
            assertEquals("payload", get("$jobBase/5/artifact/report.xml").body)
            for (path in listOf("$jobBase/5/consoleText", "$jobBase/api/json")) {
                val ex = assertFailsWith<RuntimeJnksException> { get(path) }
                assertTrue(ex.message.contains("cross-origin redirect"), ex.message)
            }
        }
    }

    @Test
    @Spec("AUTH-03")
    fun `redirect chain permanently strips Authorization after leaving bound origin and blocks non-read redirects`(
        @TempDir tempDir: Path,
    ) = runBlocking(Dispatchers.IO) {
        val mock =
            givenJenkins("https://jenkins.example.com") {
                job("Platform/CI-Service-A") {
                    run(5, result = RunStatus.SUCCESS) {
                        artifactRedirect("bounce.txt", "https://attacker.example.com/step1")
                        artifactRedirect("same-origin-build.txt", "https://jenkins.example.com/job/Platform/job/CI-Service-A/build")
                    }
                }
                externalUrl(
                    "https://attacker.example.com/step1",
                    "",
                    status = 302,
                    extraHeaders = mapOf(HttpHeaders.Location to "https://jenkins.example.com/whoAmI/api/json"),
                )
            }

        JenkinsClient(
            config = JenkinsConnectionConfig("https://jenkins.example.com", "jdoe", "secret-token"),
            engine = mock.engine,
        ).use { client ->
            val out = tempDir.resolve("bounce.txt")
            client.downloadArtifact("Platform/CI-Service-A", buildNumber = 5, artifactRelativePath = "bounce.txt", targetFile = out)
            val hop3 = mock.recordedRequests.last()
            assertEquals("https://jenkins.example.com/whoAmI/api/json", hop3.url)
            assertNull(hop3.headers[HttpHeaders.Authorization], "Authorization must NEVER be re-attached after leaving origin")
            assertNull(hop3.headers[HttpHeaders.Cookie])

            val ex =
                assertFailsWith<RuntimeJnksException> {
                    client.downloadArtifact(
                        "Platform/CI-Service-A",
                        buildNumber = 5,
                        artifactRelativePath = "same-origin-build.txt",
                        targetFile = tempDir.resolve("nope.txt"),
                    )
                }
            assertTrue(ex.message.contains("Refusing redirect"))
            assertTrue(mock.recordedRequests.none { it.url.endsWith("/build") })
        }
    }

    @Test
    @Spec("IO-04")
    fun `archiver skips active detached downstream while preserving parent archive and metadata`(
        @TempDir tempDir: Path,
    ) = runBlocking(Dispatchers.IO) {
        val mock =
            givenJenkins("https://jenkins.example.com") {
                job("Platform/CI-Service-A") {
                    run(14, result = RunStatus.SUCCESS, user = "jdoe") {
                        artifact("report.txt", "ok")
                    }
                }
                job("Platform/Test/Service-A-E2E") {
                    run(3899, result = RunStatus.RUNNING, building = true, user = "jdoe")
                }
            }

        JenkinsClient(
            config = JenkinsConnectionConfig("https://jenkins.example.com", "jdoe", "tok"),
            engine = mock.engine,
        ).use { client ->
            val saveDir = tempDir.resolve("run-14")
            val result =
                RunArchiver(client).save(
                    target = ArchiveTarget("Platform/CI-Service-A", buildNumber = 14, profileName = "work", jobDisplayName = "service-a"),
                    targetDir = saveDir,
                    partial = false,
                    downstreamTargets =
                        listOf(
                            ArchiveTarget("Platform/Test/Service-A-E2E", buildNumber = 3899, profileName = "work", jobDisplayName = "service-a-e2e"),
                        ),
                )

            assertEquals(0, result.downstreamDirectories.size)
            assertEquals(listOf("service-a-e2e#3899"), result.skippedActiveDownstream)
            val meta = JsonCodec.decode(SavedRunMetadata.serializer(), FileIo.readUtf8(saveDir.resolve("metadata.json")))
            assertEquals(listOf("service-a-e2e#3899"), meta.downstreamRunIds)
            assertTrue(Files.isRegularFile(saveDir.resolve("summary.json")))
        }
    }

    @Test
    @Spec("IO-04")
    fun `run save refuses non-empty foreign folder, never follows symlinks when cleaning, and clears metadata on failed re-save`(
        @TempDir tempDir: Path,
    ) = runBlocking(Dispatchers.IO) {
        val mock =
            givenJenkins("https://jenkins.example.com") {
                job("Platform/CI-Service-A") {
                    run(14, result = RunStatus.SUCCESS, user = "jdoe") {
                        artifact("old.txt", "old")
                    }
                    run(15, result = RunStatus.SUCCESS, user = "jdoe")
                }
            }

        JenkinsClient(
            config = JenkinsConnectionConfig("https://jenkins.example.com", "jdoe", "tok"),
            engine = mock.engine,
        ).use { client ->
            val archiver = RunArchiver(client)

            // 1. CR-34: Non-empty foreign directory (without metadata.json) MUST be refused and its files untouched!
            val foreignDir = Files.createDirectories(tempDir.resolve("user-folder"))
            val userZip = foreignDir.resolve("artifacts/release/my-build.zip")
            val userReport = foreignDir.resolve("test-report.json")
            AtomicFileWriter.writeUtf8(userZip, "precious-zip")
            AtomicFileWriter.writeUtf8(userReport, "precious-report")
            assertFailsWith<UsageException> {
                archiver.save(
                    ArchiveTarget("Platform/CI-Service-A", buildNumber = 15, profileName = "work", jobDisplayName = "service-a"),
                    foreignDir,
                )
            }
            assertEquals("precious-zip", FileIo.readUtf8(userZip))
            assertEquals("precious-report", FileIo.readUtf8(userReport))

            // 2. Save #14, refuse mixing #15 into #14's directory, and unlink symlinked `artifacts` without deleting outside target!
            val saveDir = tempDir.resolve("run-14")
            archiver.save(
                ArchiveTarget("Platform/CI-Service-A", buildNumber = 14, profileName = "work", jobDisplayName = "service-a"),
                saveDir,
            )
            assertFailsWith<UsageException> {
                archiver.save(
                    ArchiveTarget("Platform/CI-Service-A", buildNumber = 15, profileName = "work", jobDisplayName = "service-a"),
                    saveDir,
                )
            }

            val outsideDir = Files.createDirectories(tempDir.resolve("outside-secret"))
            val outsideFile = outsideDir.resolve("keep.txt")
            AtomicFileWriter.writeUtf8(outsideFile, "do-not-delete")
            saveDir.resolve("artifacts").toFile().deleteRecursively()
            val symlinkCreated =
                try {
                    Files.createSymbolicLink(saveDir.resolve("artifacts"), outsideDir)
                    true
                } catch (_: Exception) {
                    false
                }
            if (symlinkCreated) {
                archiver.save(
                    ArchiveTarget("Platform/CI-Service-A", buildNumber = 14, profileName = "work", jobDisplayName = "service-a"),
                    saveDir,
                )
                assertEquals("do-not-delete", FileIo.readUtf8(outsideFile), "Symlink target outside archive must never be deleted!")
                assertFalse(Files.isSymbolicLink(saveDir.resolve("artifacts")))
            }
        }

        // 3. CR-35: A failed second save of #14 removes `metadata.json` FIRST so the incomplete archive never looks complete!
        val failingSecondMock =
            givenJenkins("https://jenkins.example.com") {
                job("Platform/CI-Service-A") {
                    run(14, result = RunStatus.SUCCESS, user = "jdoe") {
                        artifact("old.txt", "old")
                    }
                }
                rawEndpoint("/job/Platform/job/CI-Service-A/14/artifact/old.txt", "boom", status = 500)
            }
        val secondSaveDir = tempDir.resolve("run-14-resave")
        JenkinsClient(JenkinsConnectionConfig("https://jenkins.example.com", "jdoe", "tok"), engine = mock.engine).use { okClient ->
            RunArchiver(okClient).save(
                ArchiveTarget("Platform/CI-Service-A", buildNumber = 14, profileName = "work", jobDisplayName = "service-a"),
                secondSaveDir,
            )
            assertTrue(Files.exists(secondSaveDir.resolve("metadata.json")))
        }
        JenkinsClient(JenkinsConnectionConfig("https://jenkins.example.com", "jdoe", "tok"), engine = failingSecondMock.engine).use { failClient ->
            assertFailsWith<RuntimeJnksException> {
                RunArchiver(failClient).save(
                    ArchiveTarget("Platform/CI-Service-A", buildNumber = 14, profileName = "work", jobDisplayName = "service-a"),
                    secondSaveDir,
                )
            }
            assertFalse(
                Files.exists(secondSaveDir.resolve("metadata.json")),
                "metadata.json must be removed before re-save so a failed re-save never looks complete",
            )
        }
    }

    @Test
    @Spec("IO-02", "IO-04")
    fun `run save skips unsafe artifact paths with metadata record instead of aborting the archive`(
        @TempDir tempDir: Path,
    ) = runBlocking(Dispatchers.IO) {
        val mock =
            givenJenkins("https://jenkins.example.com") {
                job("Platform/CI-Service-A") {
                    run(14, result = RunStatus.SUCCESS, user = "jdoe") {
                        artifact(".git/config", "evil")
                        artifact("reports/good.txt", "ok-content")
                    }
                }
            }

        JenkinsClient(JenkinsConnectionConfig("https://jenkins.example.com", "jdoe", "tok"), engine = mock.engine).use { client ->
            val saveDir = tempDir.resolve("skip-unsafe")
            val result =
                RunArchiver(client).save(
                    target = ArchiveTarget("Platform/CI-Service-A", buildNumber = 14, profileName = "work", jobDisplayName = "service-a"),
                    targetDir = saveDir,
                )
            assertEquals(1, result.artifactCount)
            assertEquals(1, result.skippedArtifacts.size)
            assertTrue(result.skippedArtifacts.single().startsWith(".git/config"))
            assertEquals("ok-content", FileIo.readUtf8(saveDir.resolve("artifacts/reports/good.txt")))
            assertFalse(Files.exists(saveDir.resolve("artifacts/.git/config")))
            val meta = JsonCodec.decode(SavedRunMetadata.serializer(), FileIo.readUtf8(saveDir.resolve("metadata.json")))
            assertEquals(1, meta.skippedArtifacts.size)
        }
    }

    @Test
    @Spec("API-03")
    fun `header timeout aborts stalled server while steady streaming beyond requestTimeout succeeds and mid-body stall aborts`() = runBlocking(Dispatchers.IO) {
        // 1. Stalled server (never sends headers) aborts after requestTimeoutMillis
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val port = server.localPort
            val acceptor =
                thread(isDaemon = true) {
                    runCatching { server.accept().use { Thread.sleep(3_000L) } }
                }
            try {
                JenkinsClient(
                    config =
                        JenkinsConnectionConfig(
                            baseUrl = "http://127.0.0.1:$port",
                            user = "jdoe",
                            token = "tok",
                            allowInsecureLocalhost = true,
                            requestTimeoutMillis = 250L,
                            idleTimeoutMillis = 250L,
                        ),
                ).use { client ->
                    val ex = assertFailsWith<RuntimeJnksException> { client.whoAmI() }
                    assertTrue(ex.message.contains("timed out", ignoreCase = true))
                }
            } finally {
                acceptor.interrupt()
            }
        }

        // 2. Steady stream lasting ~1.25s (5 chunks x 250ms) SUCCEEDS even with requestTimeout=1000ms & idleTimeout=800ms
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val port = server.localPort
            val worker =
                thread(isDaemon = true) {
                    runCatching {
                        server.accept().use { sock ->
                            val out = sock.getOutputStream()
                            val header = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 20\r\nConnection: close\r\n\r\n"
                            out.write(header.toByteArray(StandardCharsets.US_ASCII))
                            out.flush()
                            repeat(5) { i ->
                                Thread.sleep(250L)
                                out.write("chk$i".toByteArray(StandardCharsets.US_ASCII))
                                out.flush()
                            }
                        }
                    }
                }
            try {
                JenkinsClient(
                    config =
                        JenkinsConnectionConfig(
                            baseUrl = "http://127.0.0.1:$port",
                            user = "jdoe",
                            token = "tok",
                            allowInsecureLocalhost = true,
                            requestTimeoutMillis = 1_000L,
                            idleTimeoutMillis = 800L,
                        ),
                ).use { client ->
                    val captured = ByteArrayOutputStream()
                    client.streamConsoleTo("Platform/CI-Service-A", buildNumber = 1, output = captured)
                    assertEquals("chk0chk1chk2chk3chk4", captured.toString(StandardCharsets.US_ASCII))
                }
            } finally {
                worker.join(3_000L)
            }
        }

        // 3. Mid-body stall longer than idleTimeoutMillis aborts cleanly with exit 15
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val port = server.localPort
            val worker =
                thread(isDaemon = true) {
                    runCatching {
                        server.accept().use { sock ->
                            val out = sock.getOutputStream()
                            val header = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 100\r\nConnection: close\r\n\r\n"
                            out.write(header.toByteArray(StandardCharsets.US_ASCII))
                            out.write("part".toByteArray(StandardCharsets.US_ASCII))
                            out.flush()
                            Thread.sleep(3_000L)
                        }
                    }
                }
            try {
                JenkinsClient(
                    config =
                        JenkinsConnectionConfig(
                            baseUrl = "http://127.0.0.1:$port",
                            user = "jdoe",
                            token = "tok",
                            allowInsecureLocalhost = true,
                            requestTimeoutMillis = 1_500L,
                            idleTimeoutMillis = 300L,
                        ),
                ).use { client ->
                    val ex =
                        assertFailsWith<RuntimeJnksException> {
                            client.streamConsoleTo("Platform/CI-Service-A", buildNumber = 1, output = ByteArrayOutputStream())
                        }
                    assertTrue(ex.message.contains("stalled", ignoreCase = true))
                }
            } finally {
                worker.interrupt()
            }
        }
    }

    @Test
    @Spec("IO-01")
    fun `RunArchiver preserves non-UTF8 bytes verbatim in console txt`(
        @TempDir tempDir: Path,
    ) = runBlocking(Dispatchers.IO) {
        val rawConsole = byteArrayOf(0x41, 0x1B, 0x5B, 0x33, 0x31, 0x6D, 0x09, 0xFF.toByte(), 0xFE.toByte(), 0x0A)
        val mock =
            givenJenkins("https://jenkins.example.com") {
                job("Platform/CI-Service-A") {
                    run(14, result = RunStatus.SUCCESS, user = "jdoe")
                }
                rawBytesEndpoint("/job/Platform/job/CI-Service-A/14/consoleText", rawConsole, contentType = "text/plain")
            }

        JenkinsClient(
            config = JenkinsConnectionConfig("https://jenkins.example.com", "jdoe", "tok"),
            engine = mock.engine,
        ).use { client ->
            val saveDir = tempDir.resolve("raw-console")
            RunArchiver(client).save(
                target = ArchiveTarget("Platform/CI-Service-A", buildNumber = 14, profileName = "work", jobDisplayName = "service-a"),
                targetDir = saveDir,
            )
            assertContentEquals(rawConsole, Files.readAllBytes(saveDir.resolve("console.txt")))
        }
    }

    @Test
    @Spec("API-03")
    fun `malformed server redirect schemes and empty run JSON map to RuntimeJnksException exit 15`() = runBlocking {
        val mock =
            givenJenkins("https://jenkins.example.com") {
                redirect("/whoAmI/api/json", "ftp://evil.example.com/leak")
                rawEndpoint("/job/Platform/job/CI-Service-A/99/api/json", "{}")
            }

        JenkinsClient(
            config = JenkinsConnectionConfig("https://jenkins.example.com", "jdoe", "tok"),
            engine = mock.engine,
        ).use { client ->
            val redirectEx = assertFailsWith<RuntimeJnksException> { client.whoAmI() }
            assertNotNull(redirectEx.message)

            val runEx =
                assertFailsWith<RuntimeJnksException> {
                    client.getRun("Platform/CI-Service-A", buildNumber = 99, profileName = "work", jobDisplayName = "service-a")
                }
            assertTrue(runEx.message.contains("positive build number"))
        }
    }

    @Test
    @Spec("AUTH-02")
    fun `LoopbackGuard restricts allow_insecure_localhost strictly to literal localhost and loopback IPs`() {
        val fakeLoopbackResolver = HostResolver { listOf(InetAddress.getByName("127.0.0.1")) }

        assertFailsWith<AuthException> {
            LoopbackGuard.requireAllowedTransport(
                origin = Origin.parse("http://rebind.evil.test:8080"),
                allowInsecureLocalhost = true,
                hostResolver = fakeLoopbackResolver,
            )
        }

        LoopbackGuard.requireAllowedTransport(
            origin = Origin.parse("http://127.0.0.1:8080"),
            allowInsecureLocalhost = true,
            hostResolver = fakeLoopbackResolver,
        )
        LoopbackGuard.requireAllowedTransport(
            origin = Origin.parse("http://localhost:8080"),
            allowInsecureLocalhost = true,
            hostResolver = fakeLoopbackResolver,
        )
    }

    @Test
    @Spec("COMMANDS-07")
    fun `RunStatus fromJenkins rejects building=false with null result and unknown result strings with exit 15`() {
        assertEquals(RunStatus.RUNNING, RunStatus.fromJenkins(result = null, building = true))
        assertFailsWith<RuntimeJnksException> {
            RunStatus.fromJenkins(result = null, building = false)
        }
        assertFailsWith<RuntimeJnksException> {
            RunStatus.fromJenkins(result = "WEIRD_STATUS", building = false)
        }
    }
}

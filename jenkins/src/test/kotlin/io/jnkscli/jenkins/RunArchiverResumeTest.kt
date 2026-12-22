package io.jnkscli.jenkins

import io.jnkscli.core.io.AtomicFileWriter
import io.jnkscli.core.io.FileIo
import io.jnkscli.core.io.JsonCodec
import io.jnkscli.core.io.SafePathResolver
import io.jnkscli.core.model.ExitCode
import io.jnkscli.core.model.RunStatus
import io.jnkscli.core.model.RuntimeJnksException
import io.jnkscli.core.model.SavedRunMetadata
import io.jnkscli.core.model.Slugger
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.UsageException
import io.jnkscli.jenkins.fixtures.JenkinsServerBuilder
import io.jnkscli.jenkins.fixtures.MockJenkinsServer
import io.jnkscli.jenkins.fixtures.givenJenkins
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * `IO-04` interrupted-save recovery: the `.jnks-incomplete.json` in-progress marker, same-run resume,
 * foreign-marker refusal, the read-only `RunArchiver.checkSaveTarget` pre-check, and filesystem error wrapping.
 */
class RunArchiverResumeTest {
    private val marker = RunArchiver.IN_PROGRESS_MARKER
    private val target = ArchiveTarget("Platform/CI-Service-A", buildNumber = 14, profileName = "work", jobDisplayName = "service-a")
    private val downstreamTarget =
        ArchiveTarget("Platform/Test/Service-A-E2E", buildNumber = 3899, profileName = "work", jobDisplayName = "service-a-e2e")
    private val runId = "service-a#14"

    @Test
    @Spec("IO-04")
    fun `fresh save interrupted by artifact 500 leaves marker without metadata and a same-run retry completes it`(
        @TempDir tempDir: Path,
    ) = runBlocking(Dispatchers.IO) {
        val saveDir = tempDir.resolve("run-14")

        val failure = assertFailsWith<RuntimeJnksException> { save(failingServer(), saveDir) }
        assertEquals(ExitCode.RUNTIME_ERROR, failure.exitCode)
        assertEquals(runId, markerRunId(saveDir))
        assertFalse(Files.exists(saveDir.resolve("metadata.json")), "a failed save must never look complete")
        for (written in listOf("console.txt", "wfapi.json", "test-report.json")) {
            assertTrue(Files.isRegularFile(saveDir.resolve(written)), "expected partial '$written' from the failed save")
        }

        val result = save(healthyServer(), saveDir)

        assertCompleteArchive(saveDir)
        assertEquals(runId, result.metadata.runId)
        assertEquals("ok", FileIo.readUtf8(saveDir.resolve("artifacts/report.txt")))
    }

    @Test
    @Spec("IO-04")
    fun `failed re-save of a complete archive keeps marker without metadata and a retry completes it`(
        @TempDir tempDir: Path,
    ) = runBlocking(Dispatchers.IO) {
        val saveDir = tempDir.resolve("run-14")
        save(healthyServer(), saveDir)
        assertCompleteArchive(saveDir)

        assertFailsWith<RuntimeJnksException> { save(failingServer(), saveDir) }
        assertEquals(runId, markerRunId(saveDir))
        assertFalse(Files.exists(saveDir.resolve("metadata.json")), "CR-35: failed re-save must remove metadata.json")

        save(healthyServer(), saveDir)
        assertCompleteArchive(saveDir)
    }

    @Test
    @Spec("IO-04")
    fun `interrupted downstream sub-archive follows the same marker rule and is completed by a retry`(
        @TempDir tempDir: Path,
    ) = runBlocking(Dispatchers.IO) {
        val saveDir = tempDir.resolve("run-14")
        val downstreamDir =
            saveDir.resolve("downstream").resolve(
                Slugger.runDirectoryName(downstreamTarget.jobDisplayName, downstreamTarget.child, downstreamTarget.buildNumber),
            )
        val failingDownstream =
            server { rawEndpoint("/job/Platform/job/Test/job/Service-A-E2E/3899/artifact/e2e.txt", "boom", status = 500) }

        assertFailsWith<RuntimeJnksException> { save(failingDownstream, saveDir, listOf(downstreamTarget)) }
        assertEquals(runId, markerRunId(saveDir))
        assertEquals("service-a-e2e#3899", markerRunId(downstreamDir))
        assertFalse(Files.exists(saveDir.resolve("metadata.json")))
        assertFalse(Files.exists(downstreamDir.resolve("metadata.json")))

        val result = save(server(), saveDir, listOf(downstreamTarget))

        assertEquals(listOf(downstreamDir), result.downstreamDirectories)
        assertCompleteArchive(saveDir)
        assertCompleteArchive(downstreamDir)
        assertEquals("e2e-ok", FileIo.readUtf8(downstreamDir.resolve("artifacts/e2e.txt")))

        // A downstream folder whose marker names another run is refused, so the parent save fails as usage.
        Files.delete(downstreamDir.resolve("metadata.json"))
        writeMarker(downstreamDir, "other-job#1")
        assertFailsWith<UsageException> { save(server(), saveDir, listOf(downstreamTarget)) }
        assertEquals("other-job#1", markerRunId(downstreamDir))
        assertTrue(Files.isRegularFile(downstreamDir.resolve("console.txt")))
    }

    @Test
    @Spec("IO-04")
    fun `marker naming another run or unreadable marker is refused with files intact`(
        @TempDir tempDir: Path,
    ) = runBlocking(Dispatchers.IO) {
        val foreignDir = Files.createDirectories(tempDir.resolve("other-run"))
        val userFile = foreignDir.resolve("console.txt")
        AtomicFileWriter.writeUtf8(userFile, "precious-console")
        writeMarker(foreignDir, "service-a#15")

        val refused = assertFailsWith<UsageException> { save(healthyServer(), foreignDir) }
        assertEquals(ExitCode.USAGE_OR_VALIDATION, refused.exitCode)
        assertTrue(refused.message.contains("service-a#15"), refused.message)
        assertEquals("precious-console", FileIo.readUtf8(userFile))
        assertEquals("service-a#15", markerRunId(foreignDir))
        assertFalse(Files.exists(foreignDir.resolve("metadata.json")))
        assertFailsWith<UsageException> { RunArchiver.checkSaveTarget(foreignDir, runId) }

        for (badMarker in listOf("not json", """{"run_id": "$runId"}""", """{"schema_version": 2, "run_id": "$runId"}""")) {
            AtomicFileWriter.writeUtf8(foreignDir.resolve(marker), badMarker)
            assertFailsWith<UsageException>("marker '$badMarker' must be treated as foreign") { save(healthyServer(), foreignDir) }
            assertEquals("precious-console", FileIo.readUtf8(userFile))
            assertEquals(badMarker, FileIo.readUtf8(foreignDir.resolve(marker)))
        }
    }

    @Test
    @Spec("IO-04")
    fun `symlinked marker is refused even when it names the same run`(
        @TempDir tempDir: Path,
    ) = runBlocking(Dispatchers.IO) {
        val outsideMarker = tempDir.resolve("outside-marker.json")
        AtomicFileWriter.writeUtf8(outsideMarker, markerJson(runId))
        val saveDir = Files.createDirectories(tempDir.resolve("run-14"))
        AtomicFileWriter.writeUtf8(saveDir.resolve("console.txt"), "precious-console")
        assumeTrue(trySymlink(saveDir.resolve(marker), outsideMarker), "symbolic links are not available on this host")

        assertFailsWith<UsageException> { save(healthyServer(), saveDir) }
        assertFailsWith<UsageException> { RunArchiver.checkSaveTarget(saveDir, runId) }
        assertTrue(Files.isSymbolicLink(saveDir.resolve(marker)))
        assertEquals(markerJson(runId), FileIo.readUtf8(outsideMarker))
        assertEquals("precious-console", FileIo.readUtf8(saveDir.resolve("console.txt")))
    }

    @Test
    @Spec("IO-04")
    fun `checkSaveTarget refuses non-directory ancestors, symlinks, foreign and untriggered non-empty folders`(
        @TempDir tempDir: Path,
    ) {
        val regularFile = tempDir.resolve("file.txt")
        AtomicFileWriter.writeUtf8(regularFile, "not a folder")
        for (bad in listOf(regularFile, regularFile.resolve("sub"), regularFile.resolve("sub/deeper"))) {
            val ex = assertFailsWith<UsageException>("expected refusal for '$bad'") { RunArchiver.checkSaveTarget(bad, runId) }
            assertEquals(ExitCode.USAGE_OR_VALIDATION, ex.exitCode)
            assertFailsWith<UsageException> { RunArchiver.checkSaveTarget(bad, null) }
        }
        assertEquals("not a folder", FileIo.readUtf8(regularFile))

        val foreignDir = Files.createDirectories(tempDir.resolve("user-folder"))
        AtomicFileWriter.writeUtf8(foreignDir.resolve("notes.txt"), "mine")
        assertFailsWith<UsageException> { RunArchiver.checkSaveTarget(foreignDir, runId) }
        assertFailsWith<UsageException> { RunArchiver.checkSaveTarget(foreignDir, null) }

        val realDir = Files.createDirectories(tempDir.resolve("real-dir"))
        val linkDir = tempDir.resolve("link-dir")
        if (trySymlink(linkDir, realDir)) {
            assertFailsWith<UsageException> { RunArchiver.checkSaveTarget(linkDir, runId) }
            assertFailsWith<UsageException> { RunArchiver.checkSaveTarget(linkDir, null) }
        }
    }

    @Test
    @Spec("IO-04")
    fun `checkSaveTarget accepts absent, empty, own complete and own interrupted archives without creating anything`(
        @TempDir tempDir: Path,
    ) = runBlocking(Dispatchers.IO) {
        val absent = tempDir.resolve("new/nested/run-14")
        RunArchiver.checkSaveTarget(absent, runId)
        RunArchiver.checkSaveTarget(absent, null)
        assertFalse(Files.exists(tempDir.resolve("new")), "checkSaveTarget must not create directories")

        val empty = Files.createDirectories(tempDir.resolve("empty"))
        RunArchiver.checkSaveTarget(empty, runId)
        RunArchiver.checkSaveTarget(empty, null)
        assertEquals(0L, Files.list(empty).use { it.count() })

        val own = tempDir.resolve("own")
        save(healthyServer(), own)
        assertEquals(runId, RunArchiver.expectedRunId(target))
        RunArchiver.checkSaveTarget(own, RunArchiver.expectedRunId(target))
        assertFailsWith<UsageException> { RunArchiver.checkSaveTarget(own, "service-a#15") }
        assertFailsWith<UsageException>("an untriggered run needs an absent or empty folder") {
            RunArchiver.checkSaveTarget(own, null)
        }

        val interrupted = tempDir.resolve("interrupted")
        assertFailsWith<RuntimeJnksException> { save(failingServer(), interrupted) }
        RunArchiver.checkSaveTarget(interrupted, runId)
        assertFailsWith<UsageException> { RunArchiver.checkSaveTarget(interrupted, "service-a#15") }
        assertEquals(runId, markerRunId(interrupted))
    }

    @Test
    @Spec("IO-04")
    fun `unwritable parent during save surfaces an exit-15 error naming the path instead of a raw IOException`(
        @TempDir tempDir: Path,
    ) = runBlocking(Dispatchers.IO) {
        assumeFalse(SafePathResolver.isWindowsHost(), "POSIX permission semantics only")
        assumeTrue(tempDir.fileSystem.supportedFileAttributeViews().contains("posix"), "POSIX permissions unsupported")
        val lockedParent = Files.createDirectories(tempDir.resolve("locked"))
        Files.setPosixFilePermissions(lockedParent, PosixFilePermissions.fromString("r-xr-xr-x"))
        try {
            assumeFalse(Files.isWritable(lockedParent), "running with privileges that ignore directory permissions")
            val saveDir = lockedParent.resolve("run-14")

            // The read-only pre-check only refuses target shape; a permission problem is a save-time runtime error.
            RunArchiver.checkSaveTarget(saveDir, runId)

            val ex = assertFailsWith<RuntimeJnksException> { save(healthyServer(), saveDir) }
            assertEquals(ExitCode.RUNTIME_ERROR, ex.exitCode)
            assertTrue(ex.message.contains(saveDir.toAbsolutePath().normalize().toString()), ex.message)
            assertIs<IOException>(ex.cause)
            assertFalse(Files.exists(saveDir))
        } finally {
            Files.setPosixFilePermissions(lockedParent, PosixFilePermissions.fromString("rwxr-xr-x"))
        }
    }

    private fun server(extra: JenkinsServerBuilder.() -> Unit = {}): MockJenkinsServer =
        givenJenkins("https://jenkins.example.com") {
            job("Platform/CI-Service-A") {
                run(14, result = RunStatus.SUCCESS, user = "jdoe") {
                    stage("Build")
                    testReport(passCount = 3)
                    artifact("report.txt", "ok")
                }
            }
            job("Platform/Test/Service-A-E2E") {
                run(3899, result = RunStatus.SUCCESS, user = null) {
                    artifact("e2e.txt", "e2e-ok")
                }
            }
            extra()
        }

    private fun healthyServer(): MockJenkinsServer = server()

    private fun failingServer(): MockJenkinsServer =
        server { rawEndpoint("/job/Platform/job/CI-Service-A/14/artifact/report.txt", "boom", status = 500) }

    private suspend fun save(
        mock: MockJenkinsServer,
        dir: Path,
        downstream: List<ArchiveTarget> = emptyList(),
    ): ArchiveResult =
        JenkinsClient(JenkinsConnectionConfig("https://jenkins.example.com", "jdoe", "tok"), engine = mock.engine).use { client ->
            RunArchiver(client).save(target = target, targetDir = dir, downstreamTargets = downstream)
        }

    private fun assertCompleteArchive(dir: Path) {
        assertTrue(Files.isRegularFile(dir.resolve("metadata.json")), "expected metadata.json in '$dir'")
        assertTrue(Files.isRegularFile(dir.resolve("summary.json")), "expected summary.json in '$dir'")
        assertFalse(Files.exists(dir.resolve(marker)), "in-progress marker must be removed after completion in '$dir'")
        JsonCodec.decode(SavedRunMetadata.serializer(), FileIo.readUtf8(dir.resolve("metadata.json")))
    }

    private fun markerRunId(dir: Path): String {
        val markerFile = dir.resolve(marker)
        assertTrue(Files.isRegularFile(markerFile), "expected in-progress marker in '$dir'")
        val json = Json.parseToJsonElement(FileIo.readUtf8(markerFile)).jsonObject
        assertEquals(1, json.getValue("schema_version").jsonPrimitive.content.toInt())
        return json.getValue("run_id").jsonPrimitive.content
    }

    private fun markerJson(id: String): String = """{"schema_version": 1, "run_id": "$id"}"""

    private fun writeMarker(
        dir: Path,
        id: String,
    ) = AtomicFileWriter.writeUtf8(dir.resolve(marker), markerJson(id))

    private fun trySymlink(
        link: Path,
        target: Path,
    ): Boolean =
        try {
            Files.createSymbolicLink(link, target)
            true
        } catch (_: Exception) {
            false
        }
}

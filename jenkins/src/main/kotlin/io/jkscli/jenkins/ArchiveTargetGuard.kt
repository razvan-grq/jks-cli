package io.jkscli.jenkins

import io.jkscli.core.io.AtomicFileWriter
import io.jkscli.core.io.FileIo
import io.jkscli.core.io.JsonCodec
import io.jkscli.core.model.JSON_SCHEMA_VERSION
import io.jkscli.core.model.RunId
import io.jkscli.core.model.RunRef
import io.jkscli.core.model.RuntimeJksException
import io.jkscli.core.model.SavedRunMetadata
import io.jkscli.core.model.Spec
import io.jkscli.core.model.UsageException
import io.jkscli.core.model.requireUsage
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/**
 * Enforces `IO-04` save-target safety (refusing symlinks, non-directories, and foreign non-empty
 * folders), manages the `.jks-incomplete.json` / `metadata.json` commit protocol, and wraps raw
 * filesystem errors into exit-15 [RuntimeJksException]s.
 */
@Spec("IO-04")
internal object ArchiveTargetGuard {
    const val IN_PROGRESS_MARKER: String = ".jks-incomplete.json"
    const val METADATA_FILE: String = "metadata.json"

    private enum class TargetState { ABSENT, EMPTY, OWN_ARCHIVE }

    fun checkSaveTarget(
        targetDir: Path,
        expectedRunId: String?,
    ) {
        val normalizedDir = targetDir.toAbsolutePath().normalize()
        withFilesystemErrorsWrapped(normalizedDir) { inspectSaveTarget(normalizedDir, expectedRunId) }
    }

    fun expectedRunId(target: ArchiveTarget): String =
        RunId(job = target.jobDisplayName, child = target.child, ref = RunRef.BuildNumber(target.buildNumber))
            .canonical()

    fun prepareArchiveDirectory(
        targetDir: Path,
        expectedRunId: String,
    ) {
        // IO-04: same refusal rules as `checkSaveTarget` (symlink, non-directory, foreign non-empty folder).
        if (inspectSaveTarget(targetDir, expectedRunId) == TargetState.ABSENT) {
            Files.createDirectories(targetDir)
        }
        // IO-04: in-progress marker FIRST, so a retry of the same run recognises an interrupted archive.
        AtomicFileWriter.writeUtf8(
            targetDir.resolve(IN_PROGRESS_MARKER),
            JsonCodec.encode(
                ArchiveInProgressMarker.serializer(),
                ArchiveInProgressMarker(schemaVersion = JSON_SCHEMA_VERSION, runId = expectedRunId),
                pretty = true,
            ),
        )
        // IO-04: remove previous completion marker before cleaning so a failed re-save never appears complete.
        Files.deleteIfExists(targetDir.resolve(METADATA_FILE))
        cleanStaleOptionalFilesNoFollow(targetDir)
    }

    inline fun <T> withFilesystemErrorsWrapped(
        targetDir: Path,
        block: () -> T,
    ): T =
        try {
            block()
        } catch (e: IOException) {
            throw filesystemFailure(targetDir, e)
        } catch (e: UncheckedIOException) {
            throw filesystemFailure(targetDir, e.cause ?: IOException(e.message))
        }

    fun validateSaveRoot(saveRoot: Path) {
        val normalized = saveRoot.toAbsolutePath().normalize()
        requireUsage(!Files.isSymbolicLink(normalized)) {
            "Refusing to save into symlink directory '$normalized' (IO-04)"
        }
        var cursor: Path? = normalized
        while (cursor != null && !Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
            cursor = cursor.parent
        }
        requireUsage(cursor == null || Files.isDirectory(cursor)) {
            "Cannot save into '$normalized': '$cursor' is not a directory (IO-04)"
        }
    }

    private fun inspectSaveTarget(
        dir: Path,
        expectedRunId: String?,
    ): TargetState =
        when {
            Files.isSymbolicLink(dir) ->
                throw UsageException("Refusing symbolic link target directory '$dir' (IO-04)")
            !Files.exists(dir, LinkOption.NOFOLLOW_LINKS) -> {
                requireDirectoryAncestor(dir)
                TargetState.ABSENT
            }
            !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) ->
                throw UsageException("Target path '$dir' exists and is not a directory (IO-04)")
            isEmptyDirectory(dir) -> TargetState.EMPTY
            expectedRunId == null ->
                throw UsageException(
                    "Target directory '$dir' is not empty. Choose a fresh or empty directory for a new run (IO-04).",
                )
            else -> {
                requireOwnArchive(dir, expectedRunId)
                TargetState.OWN_ARCHIVE
            }
        }

    private fun requireDirectoryAncestor(dir: Path) {
        var ancestor = dir.parent
        while (ancestor != null && !Files.exists(ancestor, LinkOption.NOFOLLOW_LINKS)) {
            ancestor = ancestor.parent
        }
        // Ancestors may be symlinks to directories (e.g. macOS `/var`); only the target itself must not be.
        requireUsage(ancestor == null || Files.isDirectory(ancestor)) {
            "Cannot create target directory '$dir': '$ancestor' exists and is not a directory (IO-04)"
        }
    }

    private fun isEmptyDirectory(dir: Path): Boolean = Files.list(dir).use { !it.findFirst().isPresent }

    private fun requireOwnArchive(
        dir: Path,
        expectedRunId: String,
    ) {
        val savedRunId = readOwnerRunId(dir, METADATA_FILE) { JsonCodec.decode(SavedRunMetadata.serializer(), it).runId }
        val markerRunId = readOwnerRunId(dir, IN_PROGRESS_MARKER, ::decodeMarkerRunId)
        when {
            savedRunId != null && savedRunId != expectedRunId ->
                throw UsageException(
                    "Target directory '$dir' already holds saved run '$savedRunId'; " +
                        "refusing to mix with '$expectedRunId'. Choose a different target directory (IO-04).",
                )
            markerRunId != null && markerRunId != expectedRunId ->
                throw UsageException(
                    "Target directory '$dir' holds an interrupted save of run '$markerRunId'; " +
                        "refusing to mix with '$expectedRunId'. Choose a different target directory (IO-04).",
                )
            savedRunId == null && markerRunId == null ->
                throw UsageException(
                    "Target directory '$dir' is not empty and does not hold a jks archive for '$expectedRunId'. " +
                        "Choose a fresh or empty directory (IO-04).",
                )
        }
    }

    /** Returns the `run_id` recorded in [fileName], `null` when absent; symlinked or unreadable files are foreign. */
    private fun readOwnerRunId(
        dir: Path,
        fileName: String,
        decodeRunId: (String) -> String,
    ): String? {
        val file = dir.resolve(fileName)
        return when {
            Files.isSymbolicLink(file) ->
                throw UsageException("Refusing symbolic link '$fileName' in '$dir' (IO-04)")
            !Files.exists(file, LinkOption.NOFOLLOW_LINKS) -> null
            else ->
                try {
                    require(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
                    decodeRunId(FileIo.readUtf8(file))
                } catch (_: Exception) {
                    throw UsageException(
                        "Target directory '$dir' contains an unreadable '$fileName'. Choose a fresh directory (IO-04).",
                    )
                }
        }
    }

    private fun decodeMarkerRunId(content: String): String {
        val marker = JsonCodec.decode(ArchiveInProgressMarker.serializer(), content)
        require(marker.schemaVersion == JSON_SCHEMA_VERSION) { "unsupported schema_version ${marker.schemaVersion}" }
        return marker.runId
    }

    private fun cleanStaleOptionalFilesNoFollow(targetDir: Path) {
        deleteNoFollow(targetDir.resolve("wfapi.json"))
        deleteNoFollow(targetDir.resolve("test-report.json"))
        deleteNoFollow(targetDir.resolve("artifacts"))
    }

    private fun deleteNoFollow(path: Path) {
        if (Files.isSymbolicLink(path)) {
            Files.deleteIfExists(path)
            return
        }
        if (!Files.exists(path)) return
        if (Files.isDirectory(path)) {
            Files.list(path).use { children ->
                children.forEach { child -> deleteNoFollow(child) }
            }
        }
        Files.deleteIfExists(path)
    }

    private fun filesystemFailure(
        targetDir: Path,
        e: IOException,
    ): RuntimeJksException {
        val failedPath = (e as? FileSystemException)?.file
        val location = if (failedPath == null || failedPath == targetDir.toString()) "" else " at '$failedPath'"
        val reason =
            when (e) {
                is AccessDeniedException -> "permission denied"
                is NoSuchFileException -> "no such file or directory"
                is FileSystemException -> e.reason ?: e.javaClass.simpleName
                else -> e.message ?: e.javaClass.simpleName
            }
        return RuntimeJksException("Failed to save run archive to '$targetDir'$location: $reason (IO-04)", e)
    }
}

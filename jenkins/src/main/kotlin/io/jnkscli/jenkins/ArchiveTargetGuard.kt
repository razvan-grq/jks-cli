package io.jnkscli.jenkins

import io.jnkscli.core.io.AtomicFileWriter
import io.jnkscli.core.io.FileIo
import io.jnkscli.core.io.JsonCodec
import io.jnkscli.core.model.JSON_SCHEMA_VERSION
import io.jnkscli.core.model.RunId
import io.jnkscli.core.model.RunRef
import io.jnkscli.core.model.RuntimeJnksException
import io.jnkscli.core.model.SavedRunMetadata
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.UsageException
import io.jnkscli.core.model.requireUsage
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.forEachDirectoryEntry
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.isSymbolicLink
import kotlin.io.path.useDirectoryEntries

/**
 * Enforces `IO-04` save-target safety (refusing symlinks, non-directories, and foreign non-empty
 * folders), manages the `.jnks-incomplete.json` / `metadata.json` commit protocol, and wraps raw
 * filesystem errors into exit-15 [RuntimeJnksException]s.
 */
@Spec("IO-04")
internal object ArchiveTargetGuard {
    const val IN_PROGRESS_MARKER: String = ".jnks-incomplete.json"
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
            targetDir.createDirectories()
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
        targetDir.resolve(METADATA_FILE).deleteIfExists()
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
        requireUsage(!normalized.isSymbolicLink()) {
            "Refusing to save into symlink directory '$normalized' (IO-04)"
        }
        var cursor: Path? = normalized
        while (cursor != null && !cursor.exists(LinkOption.NOFOLLOW_LINKS)) {
            cursor = cursor.parent
        }
        requireUsage(cursor == null || cursor.isDirectory()) {
            "Cannot save into '$normalized': '$cursor' is not a directory (IO-04)"
        }
    }

    private fun inspectSaveTarget(
        dir: Path,
        expectedRunId: String?,
    ): TargetState =
        when {
            dir.isSymbolicLink() ->
                throw UsageException("Refusing symbolic link target directory '$dir' (IO-04)")
            !dir.exists(LinkOption.NOFOLLOW_LINKS) -> {
                requireDirectoryAncestor(dir)
                TargetState.ABSENT
            }
            !dir.isDirectory(LinkOption.NOFOLLOW_LINKS) ->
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
        while (ancestor != null && !ancestor.exists(LinkOption.NOFOLLOW_LINKS)) {
            ancestor = ancestor.parent
        }
        // Ancestors may be symlinks to directories (e.g. macOS `/var`); only the target itself must not be.
        requireUsage(ancestor == null || ancestor.isDirectory()) {
            "Cannot create target directory '$dir': '$ancestor' exists and is not a directory (IO-04)"
        }
    }

    private fun isEmptyDirectory(dir: Path): Boolean = dir.useDirectoryEntries { it.none() }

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
                    "Target directory '$dir' is not empty and does not hold a jnks archive for '$expectedRunId'. " +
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
            file.isSymbolicLink() ->
                throw UsageException("Refusing symbolic link '$fileName' in '$dir' (IO-04)")
            !file.exists(LinkOption.NOFOLLOW_LINKS) -> null
            else ->
                try {
                    require(file.isRegularFile(LinkOption.NOFOLLOW_LINKS))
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
        if (path.isSymbolicLink()) {
            path.deleteIfExists()
            return
        }
        if (!path.exists()) return
        if (path.isDirectory()) {
            path.forEachDirectoryEntry(action = ::deleteNoFollow)
        }
        path.deleteIfExists()
    }

    private fun filesystemFailure(
        targetDir: Path,
        e: IOException,
    ): RuntimeJnksException {
        val failedPath = (e as? FileSystemException)?.file
        val location = if (failedPath == null || failedPath == targetDir.toString()) "" else " at '$failedPath'"
        val reason =
            when (e) {
                is AccessDeniedException -> "permission denied"
                is NoSuchFileException -> "no such file or directory"
                is FileSystemException -> e.reason ?: e.javaClass.simpleName
                else -> e.message ?: e.javaClass.simpleName
            }
        return RuntimeJnksException("Failed to save run archive to '$targetDir'$location: $reason (IO-04)", e)
    }
}

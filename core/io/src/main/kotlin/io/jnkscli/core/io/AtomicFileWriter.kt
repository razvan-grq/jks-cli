package io.jnkscli.core.io

import io.jnkscli.core.model.RuntimeJnksException
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.UsageException
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import okio.buffer
import okio.source
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileSystemException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.moveTo
import kotlin.io.path.outputStream
import kotlin.io.path.setPosixFilePermissions
import kotlin.uuid.Uuid

/**
 * Concurrency-safe atomic file writer (`IO-05`).
 * Writes to a sibling temporary file (with POSIX `0600` on creation when [ownerOnly] is true)
 * and atomically renames it over the target.
 */
@Spec("IO-05")
object AtomicFileWriter {
    private const val WINDOWS_REPLACE_MAX_ATTEMPTS = 10
    private const val WINDOWS_RETRY_BASE_MILLIS = 5L

    private val OWNER_ONLY_FILE_PERMS: Set<PosixFilePermission> =
        setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)

    private val OWNER_ONLY_DIR_PERMS: Set<PosixFilePermission> =
        setOf(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
            PosixFilePermission.OWNER_EXECUTE,
        )

    fun writeUtf8(
        target: Path,
        content: String,
        ownerOnly: Boolean = false,
        replaceExisting: Boolean = true,
    ) {
        writeBytes(target, content.encodeToByteArray(), ownerOnly, replaceExisting)
    }

    fun writeBytes(
        target: Path,
        bytes: ByteArray,
        ownerOnly: Boolean = false,
        replaceExisting: Boolean = true,
    ) {
        if (!replaceExisting && target.exists()) {
            throw UsageException(
                "Refusing to overwrite existing file '$target'. Pass --overwrite to replace existing files.",
            )
        }
        writeAtomic(target, ownerOnly, replaceExisting) { tmpPath ->
            FileSystem.SYSTEM.sink(tmpPath.toOkioPath()).buffer().use { sink ->
                sink.write(bytes)
                sink.flush()
            }
        }
    }

    fun writeStream(
        target: Path,
        input: InputStream,
        ownerOnly: Boolean = false,
        replaceExisting: Boolean = true,
    ): Long {
        if (!replaceExisting && target.exists()) {
            throw UsageException(
                "Refusing to overwrite existing file '$target'. Pass --overwrite to replace existing files.",
            )
        }
        var totalBytes = 0L
        writeAtomic(target, ownerOnly, replaceExisting) { tmpPath ->
            input.source().use { src ->
                FileSystem.SYSTEM.sink(tmpPath.toOkioPath()).buffer().use { sink ->
                    totalBytes = sink.writeAll(src)
                    sink.flush()
                }
            }
        }
        return totalBytes
    }

    /**
     * Opens a staged atomic file write returning a [StagedAtomicFile] handle so callers (including
     * coroutine streaming loops) can write chunks directly to disk and call [StagedAtomicFile.commit]
     * on completion. Uncommitted temp files are deleted automatically on [AutoCloseable.close].
     */
    fun beginStagedWrite(
        target: Path,
        ownerOnly: Boolean = false,
        replaceExisting: Boolean = true,
    ): StagedAtomicFile {
        val normalized = target.toAbsolutePath().normalize()
        if (!replaceExisting && normalized.exists()) {
            throw UsageException(
                "Refusing to overwrite existing file '$normalized'. Pass --overwrite to replace existing files.",
            )
        }
        val parent =
            normalized.parent
                ?: throw RuntimeJnksException("Target path '$target' has no parent directory")
        return try {
            ensureParentDir(parent, ownerOnly)
            val tmpFile = parent.resolve(".${normalized.fileName}.${Uuid.random()}.tmp")
            val createdTemp = createTempFile(tmpFile, ownerOnly)
            try {
                StagedAtomicFile(
                    tempPath = createdTemp,
                    targetPath = normalized,
                    ownerOnly = ownerOnly,
                    replaceExisting = replaceExisting,
                )
            } catch (t: Throwable) {
                runCatching { createdTemp.deleteIfExists() }
                throw t
            }
        } catch (e: IOException) {
            throw RuntimeJnksException("Failed to stage file '$normalized': ${e.message}", e)
        }
    }

    class StagedAtomicFile internal constructor(
        private val tempPath: Path,
        private val targetPath: Path,
        private val ownerOnly: Boolean,
        private val replaceExisting: Boolean,
    ) : AutoCloseable {
        val outputStream: OutputStream = tempPath.outputStream().buffered()
        private var committed: Boolean = false
        private var closed: Boolean = false

        fun commit() {
            if (committed) return
            try {
                outputStream.flush()
                outputStream.close()
                closed = true
                if (ownerOnly) {
                    applyOwnerOnlyPermissionsIfSupported(tempPath)
                }
                moveToTarget(tempPath, targetPath, replaceExisting)
                committed = true
            } catch (e: FileAlreadyExistsException) {
                throw UsageException(
                    "Refusing to overwrite existing file '$targetPath'. Pass --overwrite to replace existing files.",
                    e,
                )
            } catch (e: IOException) {
                throw RuntimeJnksException("Failed to commit file '$targetPath': ${e.message}", e)
            }
        }

        override fun close() {
            if (!closed) {
                runCatching { outputStream.close() }
                closed = true
            }
            if (!committed) {
                runCatching { tempPath.deleteIfExists() }
            }
        }
    }

    private fun writeAtomic(
        target: Path,
        ownerOnly: Boolean,
        replaceExisting: Boolean = true,
        writer: (Path) -> Unit,
    ) {
        val normalized = target.toAbsolutePath().normalize()
        val parent =
            normalized.parent
                ?: throw RuntimeJnksException("Target path '$target' has no parent directory")

        try {
            ensureParentDir(parent, ownerOnly)
            val tmpName = ".${normalized.fileName}.${Uuid.random()}.tmp"
            val tmpFile = parent.resolve(tmpName)

            val createdTemp = createTempFile(tmpFile, ownerOnly)
            try {
                writer(createdTemp)
                if (ownerOnly) {
                    applyOwnerOnlyPermissionsIfSupported(createdTemp)
                }
                moveToTarget(createdTemp, normalized, replaceExisting)
            } catch (t: Throwable) {
                runCatching { createdTemp.deleteIfExists() }
                throw t
            }
        } catch (e: FileAlreadyExistsException) {
            throw UsageException(
                "Refusing to overwrite existing file '$normalized'. Pass --overwrite to replace existing files.",
                e,
            )
        } catch (e: IOException) {
            throw RuntimeJnksException("Failed to write file '$normalized': ${e.message}", e)
        }
    }

    private fun ensureParentDir(
        parent: Path,
        ownerOnly: Boolean,
    ) {
        if (parent.exists()) return
        val supportsPosix = parent.fileSystem.supportedFileAttributeViews().contains("posix")
        if (ownerOnly && supportsPosix) {
            parent.createDirectories(PosixFilePermissions.asFileAttribute(OWNER_ONLY_DIR_PERMS))
        } else {
            parent.createDirectories()
        }
    }

    private fun createTempFile(
        tmpFile: Path,
        ownerOnly: Boolean,
    ): Path {
        val supportsPosix = tmpFile.fileSystem.supportedFileAttributeViews().contains("posix")
        return if (ownerOnly && supportsPosix) {
            tmpFile.createFile(PosixFilePermissions.asFileAttribute(OWNER_ONLY_FILE_PERMS))
        } else {
            val created = tmpFile.createFile()
            if (ownerOnly) {
                try {
                    WindowsAclSecurity.applyOwnerOnlyAclIfSupported(created)
                } catch (t: Throwable) {
                    runCatching { created.deleteIfExists() }
                    throw t
                }
            }
            created
        }
    }

    private fun applyOwnerOnlyPermissionsIfSupported(path: Path) {
        if (path.fileSystem.supportedFileAttributeViews().contains("posix")) {
            path.setPosixFilePermissions(OWNER_ONLY_FILE_PERMS)
        } else {
            WindowsAclSecurity.applyOwnerOnlyAclIfSupported(path)
        }
    }

    private fun moveToTarget(
        source: Path,
        target: Path,
        replaceExisting: Boolean,
    ) {
        if (!replaceExisting) {
            // Move without REPLACE_EXISTING so concurrent creation also fails cleanly.
            source.moveTo(target)
            return
        }
        if (!SafePathResolver.isWindowsHost()) {
            moveReplacingExisting(source, target)
            return
        }
        moveReplacingOnWindowsWithRetry(source, target)
    }

    /**
     * On Windows NTFS, `MoveFileExW` (`ATOMIC_MOVE` + `REPLACE_EXISTING`) transiently throws
     * `AccessDeniedException` or `FileSystemException` (sharing violation) when concurrent writers
     * replace the exact same destination file. Bounded retry absorbs that transient race without
     * masking missing-file or non-overwrite errors.
     */
    private fun moveReplacingOnWindowsWithRetry(
        source: Path,
        target: Path,
    ) {
        var attempt = 1
        while (true) {
            try {
                moveReplacingExisting(source, target)
                return
            } catch (e: FileSystemException) {
                if (!isRetryableWindowsMoveError(e) || attempt >= WINDOWS_REPLACE_MAX_ATTEMPTS) {
                    throw e
                }
                sleepBeforeWindowsRetry(attempt, e)
                attempt++
            }
        }
    }

    private fun moveReplacingExisting(
        source: Path,
        target: Path,
    ) {
        try {
            source.moveTo(target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            source.moveTo(target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun isRetryableWindowsMoveError(error: FileSystemException): Boolean =
        error is AccessDeniedException || error.javaClass == FileSystemException::class.java

    private fun sleepBeforeWindowsRetry(
        attempt: Int,
        cause: FileSystemException,
    ) {
        try {
            Thread.sleep(WINDOWS_RETRY_BASE_MILLIS * attempt)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            cause.addSuppressed(interrupted)
            throw cause
        }
    }
}

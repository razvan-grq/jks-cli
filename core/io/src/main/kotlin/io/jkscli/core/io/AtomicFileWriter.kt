package io.jkscli.core.io

import io.jkscli.core.model.RuntimeJksException
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import okio.buffer
import okio.source
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

/**
 * Concurrency-safe atomic file writer (R20).
 * Writes to a sibling temporary file (with POSIX `0600` on creation when [ownerOnly] is true)
 * and atomically renames it over the target.
 */
object AtomicFileWriter {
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
    ) {
        writeBytes(target, content.toByteArray(Charsets.UTF_8), ownerOnly)
    }

    fun writeBytes(
        target: Path,
        bytes: ByteArray,
        ownerOnly: Boolean = false,
    ) {
        writeAtomic(target, ownerOnly) { tmpPath ->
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
    ): Long {
        var totalBytes = 0L
        writeAtomic(target, ownerOnly) { tmpPath ->
            input.source().use { src ->
                FileSystem.SYSTEM.sink(tmpPath.toOkioPath()).buffer().use { sink ->
                    totalBytes = sink.writeAll(src)
                    sink.flush()
                }
            }
        }
        return totalBytes
    }

    private fun writeAtomic(
        target: Path,
        ownerOnly: Boolean,
        writer: (Path) -> Unit,
    ) {
        val normalized = target.toAbsolutePath().normalize()
        val parent =
            normalized.parent
                ?: throw RuntimeJksException("Target path '$target' has no parent directory")

        try {
            ensureParentDir(parent, ownerOnly)
            val tmpName = ".${normalized.fileName}.${UUID.randomUUID()}.tmp"
            val tmpFile = parent.resolve(tmpName)

            val createdTemp = createTempFile(tmpFile, ownerOnly)
            try {
                writer(createdTemp)
                if (ownerOnly) {
                    applyPosixPermissionsIfSupported(createdTemp, OWNER_ONLY_FILE_PERMS)
                }
                moveReplacing(createdTemp, normalized)
            } catch (t: Throwable) {
                runCatching { Files.deleteIfExists(createdTemp) }
                throw t
            }
        } catch (e: IOException) {
            throw RuntimeJksException("Failed to write file '$normalized': ${e.message}", e)
        }
    }

    private fun ensureParentDir(
        parent: Path,
        ownerOnly: Boolean,
    ) {
        if (Files.exists(parent)) return
        val supportsPosix = parent.fileSystem.supportedFileAttributeViews().contains("posix")
        if (ownerOnly && supportsPosix) {
            Files.createDirectories(parent, PosixFilePermissions.asFileAttribute(OWNER_ONLY_DIR_PERMS))
        } else {
            Files.createDirectories(parent)
        }
    }

    private fun createTempFile(
        tmpFile: Path,
        ownerOnly: Boolean,
    ): Path {
        val supportsPosix = tmpFile.fileSystem.supportedFileAttributeViews().contains("posix")
        return if (ownerOnly && supportsPosix) {
            Files.createFile(tmpFile, PosixFilePermissions.asFileAttribute(OWNER_ONLY_FILE_PERMS))
        } else {
            Files.createFile(tmpFile)
        }
    }

    private fun applyPosixPermissionsIfSupported(
        path: Path,
        perms: Set<PosixFilePermission>,
    ) {
        if (path.fileSystem.supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(path, perms)
        }
    }

    private fun moveReplacing(
        source: Path,
        target: Path,
    ) {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

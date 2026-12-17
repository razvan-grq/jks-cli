package io.jkscli.core.io

import io.jkscli.core.model.UsageException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * Validates and resolves relative output paths (artifacts, saved run files) safely within a
 * target root directory, rejecting path traversal (`..`), absolute paths, Windows drive prefixes,
 * null bytes, and symlink escapes (R10, R12).
 */
object SafePathResolver {
    private val WINDOWS_DRIVE_REGEX = Regex("^[a-zA-Z]:.*")

    fun resolveWithin(
        root: Path,
        relativePath: String,
    ): Path {
        if (relativePath.isBlank()) {
            throw UsageException("Relative path cannot be blank")
        }
        if (relativePath.indexOf('\u0000') != -1) {
            throw UsageException("Path contains illegal null byte")
        }
        if (relativePath.startsWith("/") || relativePath.startsWith("\\") || WINDOWS_DRIVE_REGEX.matches(relativePath)) {
            throw UsageException("Refusing absolute path '$relativePath': must be relative to target directory")
        }

        val rawSegments =
            relativePath
                .replace('\\', '/')
                .split('/')
                .filter { it.isNotEmpty() }

        for (segment in rawSegments) {
            if (segment == "..") {
                throw UsageException("Refusing unsafe path traversal in '$relativePath'")
            }
        }

        val normalizedSegments = rawSegments.filter { it != "." }
        if (normalizedSegments.isEmpty()) {
            throw UsageException("Invalid relative path '$relativePath'")
        }

        val normalizedRoot = root.toAbsolutePath().normalize()
        var current = normalizedRoot
        for (segment in normalizedSegments) {
            current = current.resolve(segment).normalize()
        }

        if (!current.startsWith(normalizedRoot) || current == normalizedRoot) {
            throw UsageException("Resolved path '$relativePath' escapes target directory '$normalizedRoot'")
        }

        verifyNoSymlinkEscape(normalizedRoot, normalizedSegments)
        return current
    }

    private fun verifyNoSymlinkEscape(
        normalizedRoot: Path,
        segments: List<String>,
    ) {
        val canonicalRoot =
            if (Files.exists(normalizedRoot)) {
                try {
                    normalizedRoot.toRealPath()
                } catch (e: IOException) {
                    throw UsageException("Unable to resolve target directory '$normalizedRoot': ${e.message}", e)
                }
            } else {
                return
            }

        var cursor = normalizedRoot
        for (segment in segments) {
            cursor = cursor.resolve(segment)
            if (Files.isSymbolicLink(cursor)) {
                throw UsageException("Refusing symbolic link in target path '$cursor'")
            }
            if (Files.exists(cursor)) {
                val realCursor =
                    try {
                        cursor.toRealPath()
                    } catch (e: IOException) {
                        throw UsageException("Unable to resolve path '$cursor': ${e.message}", e)
                    }
                if (!realCursor.startsWith(canonicalRoot)) {
                    throw UsageException("Path '$cursor' resolves outside target directory '$canonicalRoot'")
                }
            }
        }
    }
}

package io.jkscli.core.io

import io.jkscli.core.model.Slugger
import io.jkscli.core.model.Spec
import io.jkscli.core.model.UsageException
import io.jkscli.core.text.AsciiTables
import io.jkscli.core.text.PathNormalizer
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * Validates and resolves relative output paths (artifacts, saved run files) safely within a
 * target root directory, rejecting:
 * - Path traversal (`..`), absolute paths, Windows drive prefixes, null bytes, and symlinks (`IO-02`).
 * - `.git` path segments (preventing working-tree git hook/config overwrites, `IO-02`).
 * - Windows-unsafe characters (`:`, `*`, `?`, `"`, `<`, `>`, `|`), trailing dots/spaces, and
 *   Windows reserved device names (`CON`, `NUL`, `COM0`..`COM9`, `LPT0`..`LPT9`, `IO-03`).
 */
@Spec("IO-02", "IO-03")
object SafePathResolver {
    fun isWindowsHost(): Boolean =
        System.getProperty("os.name", "").startsWith("Windows", ignoreCase = true)

    fun resolveWithin(
        root: Path,
        relativePath: String,
        windowsSafe: Boolean = isWindowsHost(),
    ): Path {
        if (relativePath.isBlank()) {
            throw UsageException("Relative path cannot be blank")
        }
        if (relativePath.indexOf('\u0000') != -1) {
            throw UsageException("Path contains illegal null byte")
        }
        if (relativePath.startsWith("/") || relativePath.startsWith("\\") || AsciiTables.isWindowsDrivePrefix(relativePath)) {
            throw UsageException("Refusing absolute path '$relativePath': must be relative to target directory")
        }

        val normalizedSegments = ArrayList<String>(4)
        PathNormalizer.forEachSegment(relativePath, treatBackslashAsSeparator = true) { start, end ->
            val segment = relativePath.substring(start, end)
            if (segment == "..") {
                throw UsageException("Refusing unsafe path traversal in '$relativePath'")
            }
            if (segment != ".") {
                validateSegmentSafety(segment, relativePath, windowsSafe)
                normalizedSegments.add(segment)
            }
        }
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

    private fun validateSegmentSafety(
        segment: String,
        fullRelativePath: String,
        windowsSafe: Boolean,
    ) {
        if (segment.equals(".git", ignoreCase = true)) {
            throw UsageException(
                "Refusing path '$fullRelativePath': '.git' path segments are forbidden for safety (IO-02)",
            )
        }
        if (AsciiTables.hasControlChars(segment)) {
            throw UsageException("Refusing path '$fullRelativePath': segment '$segment' contains control characters")
        }
        if (!windowsSafe) return

        if (AsciiTables.hasWindowsIllegalChars(segment)) {
            throw UsageException("Refusing path '$fullRelativePath': segment '$segment' contains Windows-illegal characters")
        }
        if (segment.endsWith('.') || segment.endsWith(' ')) {
            throw UsageException(
                "Refusing path '$fullRelativePath': segment '$segment' ends with a trailing dot or space",
            )
        }
        if (Slugger.isWindowsReservedName(segment)) {
            throw UsageException(
                "Refusing path '$fullRelativePath': segment '$segment' is a reserved Windows device name",
            )
        }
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

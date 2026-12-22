package io.jnkscli.core.io

import io.jnkscli.core.model.Slugger
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.UsageException
import io.jnkscli.core.model.requireUsage
import io.jnkscli.core.text.AsciiTables
import io.jnkscli.core.text.PathNormalizer
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isSymbolicLink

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
        validateRawRelativePath(relativePath)
        val normalizedSegments = collectSafeSegments(relativePath, windowsSafe)

        val normalizedRoot = root.toAbsolutePath().normalize()
        val current = normalizedSegments.fold(normalizedRoot) { acc, seg -> acc.resolve(seg).normalize() }
        requireUsage(current.startsWith(normalizedRoot) && current != normalizedRoot) {
            "Resolved path '$relativePath' escapes target directory '$normalizedRoot'"
        }

        verifyNoSymlinkEscape(normalizedRoot, normalizedSegments)
        return current
    }

    private fun validateRawRelativePath(relativePath: String) {
        requireUsage(relativePath.isNotBlank()) { "Relative path cannot be blank" }
        requireUsage(relativePath.indexOf('\u0000') == -1) { "Path contains illegal null byte" }
        val isAbsoluteLike =
            relativePath.startsWith("/") ||
                relativePath.startsWith("\\") ||
                AsciiTables.isWindowsDrivePrefix(relativePath)
        requireUsage(!isAbsoluteLike) {
            "Refusing absolute path '$relativePath': must be relative to target directory"
        }
    }

    private fun collectSafeSegments(
        relativePath: String,
        windowsSafe: Boolean,
    ): List<String> {
        val segments =
            buildList {
                PathNormalizer.forEachSegment(relativePath, treatBackslashAsSeparator = true) { start, end ->
                    val segment = relativePath.substring(start, end)
                    requireUsage(segment != "..") { "Refusing unsafe path traversal in '$relativePath'" }
                    if (segment != ".") {
                        validateSegmentSafety(segment, relativePath, windowsSafe)
                        add(segment)
                    }
                }
            }
        requireUsage(segments.isNotEmpty()) { "Invalid relative path '$relativePath'" }
        return segments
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
        if (!normalizedRoot.exists()) return
        val canonicalRoot = resolveRealPathOrThrow(normalizedRoot, "target directory")

        var cursor = normalizedRoot
        for (segment in segments) {
            cursor = cursor.resolve(segment)
            verifyCursorWithinRoot(cursor, canonicalRoot)
        }
    }

    private fun verifyCursorWithinRoot(
        cursor: Path,
        canonicalRoot: Path,
    ) {
        requireUsage(!cursor.isSymbolicLink()) { "Refusing symbolic link in target path '$cursor'" }
        if (!cursor.exists()) return
        val realCursor = resolveRealPathOrThrow(cursor, "path")
        requireUsage(realCursor.startsWith(canonicalRoot)) {
            "Path '$cursor' resolves outside target directory '$canonicalRoot'"
        }
        // IO-02: also reject canonical `.git` segments (e.g. Windows 8.3 short alias `GIT~1` resolving to `.git`).
        val rel = canonicalRoot.relativize(realCursor)
        for (part in rel) {
            requireUsage(!part.toString().equals(".git", ignoreCase = true)) {
                "Refusing path '$cursor': canonical path resolves into '.git' (IO-02)"
            }
        }
    }

    private fun resolveRealPathOrThrow(
        path: Path,
        label: String,
    ): Path =
        try {
            path.toRealPath()
        } catch (e: IOException) {
            throw UsageException("Unable to resolve $label '$path': ${e.message}", e)
        }
}

package io.jkscli.cli

import io.jkscli.core.model.Spec
import io.jkscli.core.model.requireUsage
import io.jkscli.jenkins.ArchiveResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * Shared CLI reporting and save-root pre-validation helpers for `run save`, `run watch --save`,
 * and `run start --watch --save` (`IO-04`, `CLI-06`).
 */
@Spec("IO-04", "CLI-06")
internal object ArchiveOutcomeReporter {
    fun emitArchiveWarnings(
        result: ArchiveResult,
        onErr: (String) -> Unit,
    ) {
        if (result.skippedActiveDownstream.isNotEmpty()) {
            val safeSkipped = result.skippedActiveDownstream.joinToString(", ") { TerminalSanitizer.sanitizeCell(it) }
            onErr("Note: skipped archiving active downstream run(s): $safeSkipped")
        }
        if (result.skippedArtifacts.isNotEmpty()) {
            val safeArtifacts = result.skippedArtifacts.joinToString("; ") { TerminalSanitizer.sanitizeCell(it) }
            onErr("Warning: skipped unsafe artifact(s): $safeArtifacts")
        }
    }

    fun validateMultiRunSaveRoot(saveRoot: Path) {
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
}

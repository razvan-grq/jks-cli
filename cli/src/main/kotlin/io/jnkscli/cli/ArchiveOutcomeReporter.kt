package io.jnkscli.cli

import io.jnkscli.core.model.Spec
import io.jnkscli.jenkins.ArchiveResult
import io.jnkscli.jenkins.RunArchiver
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
            val safeSkipped = result.skippedActiveDownstream.joinToString(", ", transform = TerminalSanitizer::sanitizeCell)
            onErr("Note: skipped archiving active downstream run(s): $safeSkipped")
        }
        if (result.skippedArtifacts.isNotEmpty()) {
            val safeArtifacts = result.skippedArtifacts.joinToString("; ", transform = TerminalSanitizer::sanitizeCell)
            onErr("Warning: skipped unsafe artifact(s): $safeArtifacts")
        }
    }

    fun validateMultiRunSaveRoot(saveRoot: Path) = RunArchiver.validateSaveRoot(saveRoot)
}

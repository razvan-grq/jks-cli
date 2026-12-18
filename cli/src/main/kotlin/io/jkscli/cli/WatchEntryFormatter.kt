package io.jkscli.cli

import io.jkscli.core.model.Spec

/**
 * Formats terminal watch entries for `run watch` and `run start --watch` (`COMMANDS-06`, `CLI-06`).
 */
@Spec("COMMANDS-06", "CLI-06")
internal object WatchEntryFormatter {
    fun format(
        ctx: CliContext,
        entry: WatchResultEntryJson,
    ): String {
        if (ctx.global.quiet) {
            return "${entry.runId} ${entry.status.wireName}"
        }
        val clean = TerminalSanitizer::sanitizeCell
        val safeRunId = clean(entry.runId)
        val dur = DurationParser.formatMillis(entry.durationMillis)
        val savedSuffix = entry.savedTo?.let { " saved=${clean(it)}" } ?: ""
        val dsSuffix =
            if (entry.downstream.isNotEmpty()) {
                " downstream=[${entry.downstream.joinToString(", ") { "${clean(it.runId)}:${it.status.wireName}" }}]"
            } else {
                ""
            }
        val statusText = styleStatusText(ctx, entry.status.wireName, CellStyle.forRunStatus(entry.status))
        return "$safeRunId  $statusText  $dur$dsSuffix$savedSuffix"
    }

    private fun styleStatusText(
        ctx: CliContext,
        text: String,
        style: CellStyle,
    ): String {
        val sgr = style.sgr
        return if (ctx.useColor() && sgr != null) "\u001b[${sgr}m$text\u001b[0m" else text
    }
}

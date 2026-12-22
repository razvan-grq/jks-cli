package io.jnkscli.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.terminal
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import io.jnkscli.core.config.ConfigLoader
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.UsageException

/**
 * Base class for leaf commands so global flags (`-P/--profile`, `--json`, `-q/--quiet`, `--no-color`)
 * work cleanly both before and after the subcommand (e.g. `jnks --json run list` or `jnks run list --json`).
 */
@Spec("CLI-03", "CONFIG-01")
abstract class JnksSubcommand(
    name: String,
) : CliktCommand(name = name) {
    private val subProfile by option("-P", "--profile", help = "Select Jenkins profile")
    private val subJson by option("--json", help = "Machine-readable JSON output (schema_version: 1)").flag()
    private val subQuiet by option("-q", "--quiet", help = "Minimal output").flag()
    private val subNoColor by option("--no-color", help = "Disable ANSI styling").flag()

    protected fun effectiveContext(): CliContext {
        val parent = requireCliContext()
        val parentProfile = parent.global.profile
        if (parentProfile != null && subProfile != null && parentProfile != subProfile) {
            throw UsageException("Conflicting -P/--profile flags: '$parentProfile' vs '$subProfile'")
        }
        val mergedGlobal =
            GlobalOptions(
                profile = subProfile ?: parentProfile,
                json = parent.global.json || subJson,
                quiet = parent.global.quiet || subQuiet,
                noColor = parent.global.noColor || subNoColor,
            )
        return CliContext(
            deps = parent.deps,
            global = mergedGlobal,
            warningSink = { msg -> echo(msg, err = true) },
            detectedTerminalWidth = detectTerminalWidth(),
        ).also { ctx -> ConfigLoader.formerConfigHint(ctx.configDir())?.let(ctx::warn) }
    }

    private fun detectTerminalWidth(): Int? {
        val term = currentContext.terminal
        if (!term.terminalInfo.outputInteractive) return null
        return term.size.width.takeIf { it > 0 }
    }

    /**
     * Emits pre-sanitized, pre-styled human output without Mordant stripping SGR codes (`CLI-07`).
     */
    protected fun echoStyled(text: String) {
        currentContext.terminal.rawPrint(text + AlignedTableFormatter.LINE_SEPARATOR)
    }

    /**
     * Emits machine-readable output (`--json`, `-q`, `--yaml`) directly without Mordant
     * rewriting Unicode line separators (`U+0085`, `U+2028`, `U+2029`) (`CLI-02`, `IO-01`).
     */
    protected fun echoMachine(
        text: String,
        trailingNewline: Boolean = true,
    ) {
        val out = if (trailingNewline) text + AlignedTableFormatter.LINE_SEPARATOR else text
        currentContext.terminal.rawPrint(out)
    }
}

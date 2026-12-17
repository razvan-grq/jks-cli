package io.jkscli.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import io.jkscli.core.model.Spec
import io.jkscli.core.model.UsageException

/**
 * Base class for leaf commands so global flags (`-P/--profile`, `--json`, `-q/--quiet`, `--no-color`)
 * work cleanly both before and after the subcommand (e.g. `jks --json run list` or `jks run list --json`).
 */
@Spec("CLI-03")
abstract class JksSubcommand(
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
        )
    }
}

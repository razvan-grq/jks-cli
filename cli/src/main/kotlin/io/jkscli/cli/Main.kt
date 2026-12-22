package io.jkscli.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.PrintHelpMessage
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.versionOption
import io.jkscli.core.model.ExitCode
import io.jkscli.core.model.JksException
import io.jkscli.core.model.Spec
import io.jkscli.core.text.displayMessage
import io.jkscli.core.text.nullIfBlank
import java.util.Properties
import kotlin.system.exitProcess

class JksCommand(
    private val deps: CliDependencies = CliDependencies(),
    private val readOnly: Boolean = false,
) : CliktCommand(name = "jks") {
    private val profile by option("-P", "--profile", help = "Select Jenkins profile")
    private val json by option("--json", help = "Machine-readable JSON output (schema_version: 1)").flag()
    private val quiet by option("-q", "--quiet", help = "Minimal output").flag()
    private val noColor by option("--no-color", help = "Disable ANSI styling").flag()

    override val invokeWithoutSubcommand: Boolean = true

    // CLI-05: an agent that only finds the binary still learns where its rules are.
    override fun helpEpilog(context: Context): String = "AI agents: run 'jks skill' first and follow it."

    init {
        versionOption(readCliVersion(readOnly))
        val commands =
            buildList {
                add(AuthCommand())
                add(ProfileCommand())
                add(InitCommand())
                add(StatusCommand())
                add(JobCommand())
                add(AliasCommand())
                add(CompletionCommand())
                add(SkillCommand())
                if (!readOnly) {
                    add(ApiCommand())
                }
                add(RunCommand(readOnly = readOnly))
            }
        subcommands(commands)
    }

    override fun run() {
        val env = deps.envProvider()
        val effectiveNoColor = noColor || env["NO_COLOR"]?.isNotEmpty() == true
        val global =
            GlobalOptions(
                profile = profile,
                json = json,
                quiet = quiet,
                noColor = effectiveNoColor,
            )
        currentContext.findOrSetObject { CliContext(deps = deps, global = global) }

        if (currentContext.invokedSubcommand == null) {
            throw PrintHelpMessage(currentContext, error = false)
        }
    }
}

/**
 * Executes [command] with the top-level exit-code trap required by `CLI-01`:
 * - Jenkins run outcomes (`0`–`5`) and watch states (`6`–`7`) are only returned via explicit [ProgramResult] or clean completion.
 * - Clikt usage/parse errors always map to [ExitCode.USAGE_OR_VALIDATION] (`10`).
 * - Unexpected [Throwable] crashes always map to [ExitCode.RUNTIME_ERROR] (`15`), never `0`–`5`.
 */
@Spec("CLI-01", "CLI-03")
fun executeWithExitTrap(
    command: CliktCommand,
    args: Array<String>,
): Int =
    try {
        command.parse(args)
        ExitCode.SUCCESS.code
    } catch (e: ProgramResult) {
        e.statusCode
    } catch (e: PrintHelpMessage) {
        command.echoFormattedHelp(e)
        if (e.error) ExitCode.USAGE_OR_VALIDATION.code else ExitCode.SUCCESS.code
    } catch (e: PrintMessage) {
        command.echoFormattedHelp(e)
        mapPrintMessageExitCode(e.statusCode)
    } catch (e: CliktError) {
        command.echoFormattedHelp(e)
        ExitCode.USAGE_OR_VALIDATION.code
    } catch (e: JksException) {
        command.echo("Error: ${TerminalSanitizer.sanitizeCell(e.message)}", err = true)
        e.exitCode.code
    } catch (t: Throwable) {
        command.echo("Error: ${TerminalSanitizer.sanitizeCell(t.displayMessage("unexpected error"))}", err = true)
        ExitCode.RUNTIME_ERROR.code
    }

private fun mapPrintMessageExitCode(statusCode: Int): Int =
    when (statusCode) {
        ExitCode.SUCCESS.code -> ExitCode.SUCCESS.code
        in 1..5 -> ExitCode.USAGE_OR_VALIDATION.code
        else -> statusCode
    }

@Spec("RELEASE-03")
internal fun readCliVersion(readOnly: Boolean = false): String {
    val stream = JksCommand::class.java.getResourceAsStream("/jks-version.properties")
    val baseVersion =
        if (stream == null) {
            "0.6.3-SNAPSHOT"
        } else {
            stream.use { input ->
                val props = Properties()
                props.load(input)
                props.getProperty("version").nullIfBlank() ?: "0.6.3-SNAPSHOT"
            }
        }
    return if (readOnly && "(read-only)" !in baseVersion) "$baseVersion (read-only)" else baseVersion
}

fun main(args: Array<String>) {
    val exitCode = executeWithExitTrap(JksCommand(), args)
    if (exitCode != ExitCode.SUCCESS.code) {
        exitProcess(exitCode)
    }
}

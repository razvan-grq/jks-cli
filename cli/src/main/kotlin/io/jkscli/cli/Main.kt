package io.jkscli.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.PrintHelpMessage
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.parameters.options.versionOption
import io.jkscli.core.model.ExitCode
import io.jkscli.core.model.JksException
import kotlin.system.exitProcess

class JksCommand : CliktCommand(name = "jks") {
    init {
        versionOption("0.1.0-SNAPSHOT")
    }

    override fun run() {
        echo("jks skeleton ready")
    }
}

/**
 * Executes [command] with the top-level exit-code trap required by SPEC Section 4:
 * - Jenkins run outcomes (`0`–`5`) and watch states (`6`–`7`) are only returned via explicit [ProgramResult] or clean completion.
 * - Clikt usage/parse errors always map to [ExitCode.USAGE_OR_VALIDATION] (`10`).
 * - Unexpected [Throwable] crashes always map to [ExitCode.RUNTIME_ERROR] (`15`), never `0`–`5`.
 */
internal fun executeWithExitTrap(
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
        when {
            e.statusCode == ExitCode.SUCCESS.code -> ExitCode.SUCCESS.code
            e.statusCode in 1..5 -> ExitCode.USAGE_OR_VALIDATION.code
            else -> e.statusCode
        }
    } catch (e: CliktError) {
        command.echoFormattedHelp(e)
        ExitCode.USAGE_OR_VALIDATION.code
    } catch (e: JksException) {
        command.echo("Error: ${e.message}", err = true)
        e.exitCode.code
    } catch (t: Throwable) {
        val detail = t.message?.takeIf { it.isNotBlank() } ?: t::class.simpleName ?: "unexpected error"
        command.echo("Error: $detail", err = true)
        ExitCode.RUNTIME_ERROR.code
    }

fun main(args: Array<String>) {
    val exitCode = executeWithExitTrap(JksCommand(), args)
    if (exitCode != ExitCode.SUCCESS.code) {
        exitProcess(exitCode)
    }
}

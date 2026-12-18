package io.jkscli.cli

import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import io.jkscli.core.io.AtomicFileWriter
import io.jkscli.core.model.Spec
import io.jkscli.core.model.requireUsage
import io.jkscli.jenkins.JenkinsClient
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Path

@Spec("IO-01")
class RunLogCommand : JksSubcommand(name = "log") {
    private val runArg by argument(name = "run", help = RUN_ID_ARG_HELP)
    private val tail by option("--tail", help = "Print only the last N lines").int()
    private val includeDownstream by option("--downstream", help = "Include console logs of linked downstream runs").flag()
    private val outputFile by option("-o", "--output", help = "Write console log atomically to file")

    override fun run() {
        val ctx = effectiveContext()
        val tailLines = tail
        requireUsage(tailLines == null || tailLines > 0) {
            "--tail must be a positive integer, got $tailLines"
        }
        val input = ctx.resolveRunInput(runArg)
        val buildNum = requireBuildNumber(input, "Cannot fetch console log for queued run '${input.runId.canonical()}'")

        ctx.openClient(input.profile).use { client ->
            runBlocking {
                if (!includeDownstream && tailLines == null) {
                    streamSingleLog(ctx, client, input, buildNum)
                } else {
                    val combinedLog = fetchCombinedLog(client, input, buildNum, tailLines)
                    writeOutput(ctx, combinedLog)
                }
            }
        }
    }

    private suspend fun streamSingleLog(
        ctx: CliContext,
        client: JenkinsClient,
        input: ResolvedRunInput,
        buildNum: Int,
    ) {
        val out = outputFile
        if (out != null) {
            client.streamConsoleToFile(input.jenkinsJobPath, input.runId.child, buildNum, Path.of(out))
            if (!ctx.global.quiet) {
                echo("Saved console log to $out", err = true)
            }
        } else {
            val targetStream =
                if (ctx.deps.isStdoutTty()) TtySanitizingOutputStream(ctx.deps.rawOut) else ctx.deps.rawOut
            client.streamConsoleTo(input.jenkinsJobPath, input.runId.child, buildNum, targetStream)
        }
    }

    private suspend fun fetchCombinedLog(
        client: JenkinsClient,
        input: ResolvedRunInput,
        buildNum: Int,
        tailLines: Int?,
    ): ByteArray {
        val parentConsole = client.getConsoleBytes(input.jenkinsJobPath, input.runId.child, buildNum)
        val trimmedParent = applyTailBytes(parentConsole, tailLines)
        if (!includeDownstream) return trimmedParent

        val downstream =
            RunDiscovery.discoverDownstream(
                client = client,
                profile = input.profile,
                parentJobPath = input.jenkinsJobPath,
                parentChild = input.runId.child,
                parentNumber = buildNum,
            )
        val lf = '\n'.code.toByte()
        val out = ByteArrayOutputStream(trimmedParent.size + 1024)
        out.writeBytes(trimmedParent)
        var hasOutput = trimmedParent.isNotEmpty()
        var endsWithNewline = trimmedParent.isNotEmpty() && trimmedParent.last() == lf
        for (ds in downstream) {
            val dsConsole =
                client.getConsoleBytes(
                    jenkinsJobPath = ds.archiveTarget.jenkinsJobPath,
                    child = ds.archiveTarget.child,
                    buildNumber = ds.archiveTarget.buildNumber,
                )
            if (hasOutput && !endsWithNewline) {
                out.write('\n'.code)
            }
            val headerBytes = "\n=== Downstream: ${ds.ref.runId} ===\n".toByteArray(StandardCharsets.UTF_8)
            val trimmedDs = applyTailBytes(dsConsole, tailLines)
            out.writeBytes(headerBytes)
            out.writeBytes(trimmedDs)
            hasOutput = true
            endsWithNewline = if (trimmedDs.isNotEmpty()) trimmedDs.last() == lf else true
        }
        return out.toByteArray()
    }

    private fun writeOutput(
        ctx: CliContext,
        content: ByteArray,
    ) {
        val out = outputFile
        if (out != null) {
            AtomicFileWriter.writeBytes(Path.of(out), content)
            if (!ctx.global.quiet) {
                echo("Saved console log to $out", err = true)
            }
        } else {
            val targetStream =
                if (ctx.deps.isStdoutTty()) TtySanitizingOutputStream(ctx.deps.rawOut) else ctx.deps.rawOut
            targetStream.write(content)
            targetStream.flush()
        }
    }

    /**
     * Byte-exact tail preserving ANSI escapes, tabs, and non-UTF-8 bytes verbatim (`IO-01`).
     */
    private fun applyTailBytes(
        bytes: ByteArray,
        lines: Int?,
    ): ByteArray {
        if (lines == null || bytes.isEmpty()) return bytes
        val lf = '\n'.code.toByte()
        var idx = bytes.size - 1
        if (bytes[idx] == lf) {
            idx -= 1
        }
        var remaining = lines
        while (idx >= 0) {
            if (bytes[idx] == lf) {
                remaining -= 1
                if (remaining == 0) {
                    return bytes.copyOfRange(idx + 1, bytes.size)
                }
            }
            idx -= 1
        }
        return bytes
    }
}

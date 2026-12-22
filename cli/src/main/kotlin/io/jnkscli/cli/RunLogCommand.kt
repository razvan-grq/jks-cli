package io.jnkscli.cli

import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import io.jnkscli.core.io.AtomicFileWriter
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.requireUsage
import io.jnkscli.jenkins.JenkinsClient
import kotlinx.coroutines.runBlocking
import java.io.OutputStream
import java.nio.file.Path

@Spec("IO-01")
class RunLogCommand : JnksSubcommand(name = "log") {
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
                if (!includeDownstream && tailLines == null && outputFile != null) {
                    client.streamConsoleToFile(input.jenkinsJobPath, input.runId.child, buildNum, Path.of(outputFile!!))
                    if (!ctx.global.quiet) {
                        echo("Saved console log to $outputFile", err = true)
                    }
                    return@runBlocking
                }
                writeStreamingOutput(ctx, client, input, buildNum, tailLines)
            }
        }
    }

    private suspend fun writeStreamingOutput(
        ctx: CliContext,
        client: JenkinsClient,
        input: ResolvedRunInput,
        buildNum: Int,
        tailLines: Int?,
    ) {
        val out = outputFile
        if (out != null) {
            AtomicFileWriter.beginStagedWrite(Path.of(out)).use { staged ->
                streamLogsTo(client, input, buildNum, tailLines, staged.outputStream)
                staged.commit()
            }
            if (!ctx.global.quiet) {
                echo("Saved console log to $out", err = true)
            }
        } else {
            val sanitizing = if (ctx.deps.isStdoutTty()) TtySanitizingOutputStream(ctx.deps.rawOut) else null
            val targetStream = sanitizing ?: ctx.deps.rawOut
            streamLogsTo(client, input, buildNum, tailLines, targetStream)
            if (sanitizing != null) {
                sanitizing.finish()
            } else {
                targetStream.flush()
            }
        }
    }

    private suspend fun streamLogsTo(
        client: JenkinsClient,
        input: ResolvedRunInput,
        buildNum: Int,
        tailLines: Int?,
        target: OutputStream,
    ) {
        var parentState = streamOneRun(client, input.jenkinsJobPath, input.runId.child, buildNum, tailLines, target)
        if (!includeDownstream) return

        val downstream =
            RunDiscovery.discoverDownstream(
                client = client,
                profile = input.profile,
                parent = DownstreamParent(input.jenkinsJobPath, input.runId.child, buildNum),
                onWarning = { echo(it, err = true) },
            )
        var hasOutput = parentState.bytesWritten > 0L
        var endsWithNewline = parentState.endsWithNewline
        for (ds in downstream) {
            // CLI-06: finish any incomplete escape/UTF-8 state from the previous run before emitting the separator.
            (target as? TtySanitizingOutputStream)?.finish()
            if (hasOutput && !endsWithNewline) {
                target.write('\n'.code)
            }
            target.write("\n=== Downstream: ${ds.ref.runId} ===\n".encodeToByteArray())
            parentState =
                streamOneRun(
                    client = client,
                    jenkinsJobPath = ds.archiveTarget.jenkinsJobPath,
                    child = ds.archiveTarget.child,
                    buildNumber = ds.archiveTarget.buildNumber,
                    tailLines = tailLines,
                    target = target,
                )
            hasOutput = true
            endsWithNewline = if (parentState.bytesWritten > 0L) parentState.endsWithNewline else true
        }
    }

    private suspend fun streamOneRun(
        client: JenkinsClient,
        jenkinsJobPath: String,
        child: String?,
        buildNumber: Int,
        tailLines: Int?,
        target: OutputStream,
    ): TailWriteResult {
        if (tailLines != null) {
            val ring = TailLineRingBuffer(tailLines)
            client.streamConsoleTo(jenkinsJobPath, child, buildNumber, ring)
            return ring.writeTo(target)
        }
        val tracker = ByteTrackingOutputStream(target)
        val written = client.streamConsoleTo(jenkinsJobPath, child, buildNumber, tracker)
        return TailWriteResult(bytesWritten = written, endsWithNewline = tracker.lastByte == LF)
    }

    private class ByteTrackingOutputStream(
        private val delegate: OutputStream,
    ) : OutputStream() {
        var lastByte: Byte? = null
            private set

        override fun write(b: Int) {
            delegate.write(b)
            lastByte = b.toByte()
        }

        override fun write(
            b: ByteArray,
            off: Int,
            len: Int,
        ) {
            if (len == 0) return
            delegate.write(b, off, len)
            lastByte = b[off + len - 1]
        }

        override fun flush() {
            delegate.flush()
        }
    }

    private companion object {
        const val LF: Byte = '\n'.code.toByte()
    }
}

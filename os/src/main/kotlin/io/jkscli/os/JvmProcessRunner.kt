package io.jkscli.os

import io.jkscli.core.model.ProcessResult
import io.jkscli.core.model.ProcessRunner
import io.jkscli.core.model.RuntimeJksException
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * Thin [ProcessRunner] backed by JDK [ProcessBuilder].
 * Drains stdout and stderr concurrently to avoid pipe deadlocks and enforces [timeoutMillis].
 */
class JvmProcessRunner : ProcessRunner {
    override fun run(
        command: List<String>,
        workingDir: String?,
        timeoutMillis: Long,
    ): ProcessResult {
        if (command.isEmpty()) {
            throw RuntimeJksException("Cannot execute empty command")
        }
        if (timeoutMillis <= 0L) {
            throw RuntimeJksException("Command timeout must be positive, got ${timeoutMillis}ms")
        }

        val pb = ProcessBuilder(command)
        if (workingDir != null) {
            pb.directory(File(workingDir))
        }

        val process =
            try {
                pb.start()
            } catch (e: IOException) {
                throw RuntimeJksException("Failed to start '${command.first()}': ${e.message}", e)
            }

        // Close child stdin immediately so subprocesses never block waiting for interactive input.
        runCatching { process.outputStream.close() }

        val stdoutBuffer = ByteArrayOutputStream()
        val stderrBuffer = ByteArrayOutputStream()
        val outThread = drainAsync(process.inputStream, stdoutBuffer)
        val errThread = drainAsync(process.errorStream, stderrBuffer)

        val finished =
            try {
                process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                process.destroyForcibly()
                throw RuntimeJksException("Interrupted while running '${command.first()}'", e)
            }

        if (!finished) {
            process.destroyForcibly()
            outThread.join(1_000L)
            errThread.join(1_000L)
            throw RuntimeJksException(
                "Command '${command.first()}' timed out after ${timeoutMillis}ms",
            )
        }

        outThread.join()
        errThread.join()

        return ProcessResult(
            exitCode = process.exitValue(),
            stdout = stdoutBuffer.toString(StandardCharsets.UTF_8),
            stderr = stderrBuffer.toString(StandardCharsets.UTF_8),
        )
    }

    private fun drainAsync(
        stream: InputStream,
        target: ByteArrayOutputStream,
    ): Thread =
        Thread.ofVirtual().start {
            stream.use { input ->
                input.copyTo(target)
            }
        }
}

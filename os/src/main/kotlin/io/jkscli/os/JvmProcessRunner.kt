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
    ): ProcessResult = execute(command, workingDir, timeoutMillis, stdin = null)

    override fun runWithInput(
        command: List<String>,
        stdin: String,
        workingDir: String?,
        timeoutMillis: Long,
    ): ProcessResult = execute(command, workingDir, timeoutMillis, stdin = stdin)

    private fun execute(
        command: List<String>,
        workingDir: String?,
        timeoutMillis: Long,
        stdin: String?,
    ): ProcessResult {
        if (command.isEmpty()) {
            throw RuntimeJksException("Cannot execute empty command")
        }
        if (timeoutMillis <= 0L) {
            throw RuntimeJksException("Command timeout must be positive, got ${timeoutMillis}ms")
        }

        val process = startProcess(command, workingDir)
        val stdoutBuffer = ByteArrayOutputStream()
        val stderrBuffer = ByteArrayOutputStream()
        val outThread = drainAsync(process.inputStream, stdoutBuffer)
        val errThread = drainAsync(process.errorStream, stderrBuffer)

        writeStdinAndClose(process, stdin)
        awaitProcess(process, command.first(), timeoutMillis, outThread, errThread)

        return ProcessResult(
            exitCode = process.exitValue(),
            stdout = stdoutBuffer.toString(StandardCharsets.UTF_8),
            stderr = stderrBuffer.toString(StandardCharsets.UTF_8),
        )
    }

    private fun startProcess(
        command: List<String>,
        workingDir: String?,
    ): Process {
        val pb = ProcessBuilder(command)
        if (workingDir != null) {
            pb.directory(File(workingDir))
        }
        return try {
            pb.start()
        } catch (e: IOException) {
            throw RuntimeJksException("Failed to start '${command.first()}': ${e.message}", e)
        }
    }

    private fun awaitProcess(
        process: Process,
        executable: String,
        timeoutMillis: Long,
        outThread: Thread,
        errThread: Thread,
    ) {
        val finished =
            try {
                process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                process.destroyForcibly()
                throw RuntimeJksException("Interrupted while running '$executable'", e)
            }

        if (!finished) {
            process.destroyForcibly()
            outThread.join(1_000L)
            errThread.join(1_000L)
            throw RuntimeJksException("Command '$executable' timed out after ${timeoutMillis}ms")
        }
        outThread.join()
        errThread.join()
    }

    private fun writeStdinAndClose(
        process: Process,
        stdin: String?,
    ) {
        runCatching {
            process.outputStream.use { out ->
                if (stdin != null) {
                    out.write(stdin.toByteArray(StandardCharsets.UTF_8))
                    out.flush()
                }
            }
        }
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

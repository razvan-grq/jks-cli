package io.jkscli.os

import io.jkscli.core.model.ProcessResult
import io.jkscli.core.model.ProcessRunner
import io.jkscli.core.model.RuntimeJksException
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * Thin [ProcessRunner] backed by JDK [ProcessBuilder].
 * Drains stdout and stderr concurrently, streams optional stdin asynchronously so large payloads
 * cannot deadlock before [timeoutMillis], and bounds all thread joins on completion or cancellation.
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

        val resolvedCommand = WindowsExecutableResolver.resolveCommand(command, workingDir)
        val process = startProcess(resolvedCommand, workingDir)
        val stdoutBuffer = ByteArrayOutputStream()
        val stderrBuffer = ByteArrayOutputStream()
        val outThread = drainAsync(process.inputStream, stdoutBuffer)
        val errThread = drainAsync(process.errorStream, stderrBuffer)
        val stdinThread = writeStdinAsync(process, stdin)

        awaitProcess(process, command.first(), timeoutMillis, stdinThread, outThread, errThread)

        return ProcessResult(
            exitCode = process.exitValue(),
            stdout = stdoutBuffer.toString(Charsets.UTF_8),
            stderr = stderrBuffer.toString(Charsets.UTF_8),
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
        stdinThread: Thread?,
        outThread: Thread,
        errThread: Thread,
    ) {
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        val finished =
            try {
                process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                terminateAndCleanup(process, stdinThread, outThread, errThread)
                throw RuntimeJksException("Interrupted while running '$executable'", e)
            }

        if (!finished) {
            terminateAndCleanup(process, stdinThread, outThread, errThread)
            throw RuntimeJksException("Command '$executable' timed out after ${timeoutMillis}ms")
        }

        val remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
        val joinCapMillis = remainingMillis.coerceIn(MIN_DRAIN_JOIN_MILLIS, MAX_DRAIN_JOIN_MILLIS)
        joinDrainThreads(process, stdinThread, outThread, errThread, joinCapMillis)
    }

    private fun terminateAndCleanup(
        process: Process,
        stdinThread: Thread?,
        outThread: Thread,
        errThread: Thread,
    ) {
        process.destroyForcibly()
        closeStreamsQuietly(process)
        joinQuietly(stdinThread, CLEANUP_JOIN_MILLIS)
        joinQuietly(outThread, CLEANUP_JOIN_MILLIS)
        joinQuietly(errThread, CLEANUP_JOIN_MILLIS)
    }

    private fun joinDrainThreads(
        process: Process,
        stdinThread: Thread?,
        outThread: Thread,
        errThread: Thread,
        joinCapMillis: Long,
    ) {
        joinQuietly(stdinThread, joinCapMillis)
        joinQuietly(outThread, joinCapMillis)
        joinQuietly(errThread, joinCapMillis)
        if (outThread.isAlive || errThread.isAlive || stdinThread?.isAlive == true) {
            closeStreamsQuietly(process)
            joinQuietly(stdinThread, CLEANUP_JOIN_MILLIS)
            joinQuietly(outThread, CLEANUP_JOIN_MILLIS)
            joinQuietly(errThread, CLEANUP_JOIN_MILLIS)
        }
    }

    private fun closeStreamsQuietly(process: Process) {
        runCatching { process.outputStream.close() }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
    }

    private fun joinQuietly(
        thread: Thread?,
        millis: Long,
    ) {
        if (thread == null || !thread.isAlive) return
        try {
            thread.join(millis)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun writeStdinAsync(
        process: Process,
        stdin: String?,
    ): Thread? {
        if (stdin == null) {
            runCatching { process.outputStream.close() }
            return null
        }
        return Thread.ofVirtual().start {
            runCatching {
                process.outputStream.use { out ->
                    out.write(stdin.encodeToByteArray())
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
            runCatching {
                stream.use { input ->
                    input.copyTo(target)
                }
            }
        }

    private companion object {
        const val MIN_DRAIN_JOIN_MILLIS: Long = 250L
        const val MAX_DRAIN_JOIN_MILLIS: Long = 2_000L
        const val CLEANUP_JOIN_MILLIS: Long = 500L
    }
}

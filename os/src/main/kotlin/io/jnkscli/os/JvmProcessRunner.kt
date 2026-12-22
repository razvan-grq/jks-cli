package io.jnkscli.os

import io.jnkscli.core.model.ProcessResult
import io.jnkscli.core.model.ProcessRunner
import io.jnkscli.core.model.RuntimeJnksException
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
            throw RuntimeJnksException("Cannot execute empty command")
        }
        if (timeoutMillis <= 0L) {
            throw RuntimeJnksException("Command timeout must be positive, got ${timeoutMillis}ms")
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
            throw RuntimeJnksException("Failed to start '${command.first()}': ${e.message}", e)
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
                terminateAndCleanup(process, stdinThread, outThread, errThread, cleanupBudgetMillis = CLEANUP_JOIN_MILLIS)
                Thread.currentThread().interrupt()
                throw RuntimeJnksException("Interrupted while running '$executable'", e)
            }

        if (!finished) {
            terminateAndCleanup(process, stdinThread, outThread, errThread, cleanupBudgetMillis = CLEANUP_JOIN_MILLIS)
            throw RuntimeJnksException("Command '$executable' timed out after ${timeoutMillis}ms")
        }

        val remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
        val joinCapMillis = remainingMillis.coerceIn(0L, MAX_DRAIN_JOIN_MILLIS)
        joinDrainThreads(process, stdinThread, outThread, errThread, joinCapMillis)
    }

    private fun terminateAndCleanup(
        process: Process,
        stdinThread: Thread?,
        outThread: Thread,
        errThread: Thread,
        cleanupBudgetMillis: Long,
    ) {
        // RELEASE-05: clear interrupt status temporarily during bounded reaping so waitFor/join actually
        // wait for forced termination, then restore the caller's interrupt flag before returning.
        val wasInterrupted = Thread.interrupted()
        val cleanupDeadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(cleanupBudgetMillis.coerceAtLeast(0L))
        try {
            runCatching {
                process.descendants().forEach { descendant ->
                    runCatching { descendant.destroyForcibly() }
                }
            }
            process.destroyForcibly()
            closeStreamsQuietly(process)
            waitProcessUntil(process, cleanupDeadlineNanos)
            joinThreadUntil(stdinThread, cleanupDeadlineNanos)
            joinThreadUntil(outThread, cleanupDeadlineNanos)
            joinThreadUntil(errThread, cleanupDeadlineNanos)
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun joinDrainThreads(
        process: Process,
        stdinThread: Thread?,
        outThread: Thread,
        errThread: Thread,
        joinCapMillis: Long,
    ) {
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(joinCapMillis.coerceAtLeast(0L))
        joinThreadUntil(stdinThread, deadlineNanos)
        joinThreadUntil(outThread, deadlineNanos)
        joinThreadUntil(errThread, deadlineNanos)
        if (outThread.isAlive || errThread.isAlive || stdinThread?.isAlive == true) {
            closeStreamsQuietly(process)
            val closeDeadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CLEANUP_JOIN_MILLIS)
            joinThreadUntil(stdinThread, closeDeadlineNanos)
            joinThreadUntil(outThread, closeDeadlineNanos)
            joinThreadUntil(errThread, closeDeadlineNanos)
        }
    }

    private fun closeStreamsQuietly(process: Process) {
        runCatching { process.outputStream.close() }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
    }

    private fun waitProcessUntil(
        process: Process,
        deadlineNanos: Long,
    ) {
        val remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
        if (remainingMillis <= 0L) return
        try {
            process.waitFor(remainingMillis, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun joinThreadUntil(
        thread: Thread?,
        deadlineNanos: Long,
    ) {
        if (thread == null || !thread.isAlive) return
        val remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
        if (remainingMillis <= 0L) return
        try {
            thread.join(remainingMillis)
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
        const val MAX_DRAIN_JOIN_MILLIS: Long = 2_000L
        const val CLEANUP_JOIN_MILLIS: Long = 500L
    }
}

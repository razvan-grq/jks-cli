package io.jkscli.os

import io.jkscli.core.model.RuntimeJksException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class JvmProcessRunnerTest {
    private val runner = JvmProcessRunner()
    private val isWindows = System.getProperty("os.name").lowercase().contains("win")

    @Test
    fun `captures stdout stderr and exit code`() {
        val ok =
            if (isWindows) {
                runner.run(listOf("cmd", "/c", "echo hello out& echo hello err 1>&2"))
            } else {
                runner.run(listOf("sh", "-c", "printf 'hello out'; printf 'hello err' >&2"))
            }
        assertEquals(0, ok.exitCode)
        assertTrue(ok.stdout.contains("hello out"))
        assertTrue(ok.stderr.contains("hello err"))

        val fail =
            if (isWindows) {
                runner.run(listOf("cmd", "/c", "exit /b 7"))
            } else {
                runner.run(listOf("sh", "-c", "exit 7"))
            }
        assertEquals(7, fail.exitCode)
    }

    @Test
    fun `closes child stdin immediately and avoids leaking arguments on timeout`() {
        // Reading stdin to EOF exits immediately with 0 only if stdin is closed.
        val eofCmd =
            if (isWindows) {
                listOf("powershell", "-NoProfile", "-Command", "[Console]::In.ReadToEnd() | Out-Null")
            } else {
                listOf("cat")
            }
        val eofResult = runner.run(eofCmd, timeoutMillis = 5_000L)
        assertEquals(0, eofResult.exitCode)
        assertEquals("", eofResult.stdout)

        val sleepCmd =
            if (isWindows) {
                listOf("powershell", "-NoProfile", "-Command", "Start-Sleep -Seconds 5 # secret-arg-xyz")
            } else {
                listOf("sh", "-c", "sleep 5 # secret-arg-xyz")
            }
        val expectedBinary = if (isWindows) "'powershell'" else "'sh'"
        val timeoutEx =
            assertFailsWith<RuntimeJksException> {
                runner.run(sleepCmd, timeoutMillis = 150L)
            }
        assertTrue(timeoutEx.message.contains(expectedBinary))
        assertTrue(!timeoutEx.message.contains("secret-arg-xyz"))

        assertFailsWith<RuntimeJksException> {
            runner.run(listOf("echo", "hi"), timeoutMillis = 0L)
        }
    }

    @Test
    fun `throws RuntimeJksException on timeout or missing executable`() {
        val sleepCmd =
            if (isWindows) {
                listOf("powershell", "-NoProfile", "-Command", "Start-Sleep -Seconds 5")
            } else {
                listOf("sh", "-c", "sleep 5")
            }
        assertFailsWith<RuntimeJksException> {
            runner.run(sleepCmd, timeoutMillis = 150L)
        }
        val missing =
            assertFailsWith<RuntimeJksException> {
                runner.run(listOf("jks-nonexistent-binary-xyz-12345"))
            }
        assertTrue(missing.message.contains("Failed to start"))
    }
}

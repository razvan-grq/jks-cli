package io.jkscli.os

import io.jkscli.core.model.RuntimeJksException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class JvmProcessRunnerTest {
    private val runner = JvmProcessRunner()

    @Test
    fun `captures stdout stderr and exit code`() {
        val ok = runner.run(listOf("sh", "-c", "printf 'hello out'; printf 'hello err' >&2"))
        assertEquals(0, ok.exitCode)
        assertEquals("hello out", ok.stdout)
        assertEquals("hello err", ok.stderr)

        val fail = runner.run(listOf("sh", "-c", "exit 7"))
        assertEquals(7, fail.exitCode)
    }

    @Test
    fun `closes child stdin immediately and avoids leaking arguments on timeout`() {
        // `cat` exits immediately with 0 only if stdin is closed (EOF).
        val catResult = runner.run(listOf("cat"), timeoutMillis = 2_000L)
        assertEquals(0, catResult.exitCode)
        assertEquals("", catResult.stdout)

        val timeoutEx =
            assertFailsWith<RuntimeJksException> {
                runner.run(listOf("sh", "-c", "sleep 5 # secret-arg-xyz"), timeoutMillis = 100L)
            }
        assertTrue(timeoutEx.message.contains("'sh'"))
        assertTrue(!timeoutEx.message.contains("secret-arg-xyz"))

        assertFailsWith<RuntimeJksException> {
            runner.run(listOf("echo", "hi"), timeoutMillis = 0L)
        }
    }

    @Test
    fun `throws RuntimeJksException on timeout or missing executable`() {
        assertFailsWith<RuntimeJksException> {
            runner.run(listOf("sh", "-c", "sleep 5"), timeoutMillis = 100L)
        }
        val missing =
            assertFailsWith<RuntimeJksException> {
                runner.run(listOf("jks-nonexistent-binary-xyz-12345"))
            }
        assertTrue(missing.message.contains("Failed to start"))
    }
}

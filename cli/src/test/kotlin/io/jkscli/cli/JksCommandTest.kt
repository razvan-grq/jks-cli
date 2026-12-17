package io.jkscli.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.testing.test
import io.jkscli.core.model.AuthException
import io.jkscli.core.model.ExitCode
import io.jkscli.core.model.Spec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class JksCommandTest {
    @Test
    @Spec("RELEASE-03")
    fun `version flag prints version and exits 0`() {
        val result = JksCommand().test("--version")
        assertEquals(0, result.statusCode)
        assertTrue(result.stdout.contains(readCliVersion()))
    }

    @Test
    @Spec("CLI-01")
    fun `unknown option maps to exit code 10 instead of Clikt default 1`() {
        val exitCode = executeWithExitTrap(JksCommand(), arrayOf("--does-not-exist"))
        assertEquals(ExitCode.USAGE_OR_VALIDATION.code, exitCode)
    }

    @Test
    fun `version flag returns exit code 0 through exit-code trap`() {
        val exitCode = executeWithExitTrap(JksCommand(), arrayOf("--version"))
        assertEquals(ExitCode.SUCCESS.code, exitCode)
    }

    @Test
    fun `help flag returns exit code 0`() {
        val exitCode = executeWithExitTrap(JksCommand(), arrayOf("--help"))
        assertEquals(ExitCode.SUCCESS.code, exitCode)
    }

    @Test
    fun `explicit ProgramResult preserves Jenkins build exit codes`() {
        val failingBuildCommand =
            object : CliktCommand(name = "jks") {
                override fun run() {
                    throw ProgramResult(ExitCode.BUILD_FAILURE.code)
                }
            }

        assertEquals(ExitCode.BUILD_FAILURE.code, executeWithExitTrap(failingBuildCommand, emptyArray()))
    }

    @Test
    fun `JksException maps cleanly to its domain exit code`() {
        val authFailCommand =
            object : CliktCommand(name = "jks") {
                override fun run() {
                    throw AuthException("token origin mismatch")
                }
            }

        assertEquals(ExitCode.AUTH_FAILED.code, executeWithExitTrap(authFailCommand, emptyArray()))
    }

    @Test
    fun `unexpected runtime exception maps to exit code 15`() {
        val crashingCommand =
            object : CliktCommand(name = "jks") {
                override fun run() {
                    error("boom")
                }
            }

        assertEquals(ExitCode.RUNTIME_ERROR.code, executeWithExitTrap(crashingCommand, emptyArray()))
    }
}

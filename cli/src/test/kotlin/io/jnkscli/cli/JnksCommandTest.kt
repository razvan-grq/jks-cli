package io.jnkscli.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.testing.test
import io.jnkscli.core.model.AuthException
import io.jnkscli.core.model.BuildVersion
import io.jnkscli.core.model.ExitCode
import io.jnkscli.core.model.Spec
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class JnksCommandTest {
    @Test
    @Spec("RELEASE-03")
    fun `version flag prints version and exits 0`() {
        val result = JnksCommand().test("--version")
        assertEquals(0, result.statusCode)
        assertTrue(result.stdout.contains(readCliVersion()))
        assertNotEquals(BuildVersion.UNKNOWN, BuildVersion.current)
    }

    @Test
    @Spec("CLI-01")
    fun `unknown option maps to exit code 10 instead of Clikt default 1`() {
        val exitCode = executeWithExitTrap(JnksCommand(), arrayOf("--does-not-exist"))
        assertEquals(ExitCode.USAGE_OR_VALIDATION.code, exitCode)
    }

    @Test
    fun `version flag returns exit code 0 through exit-code trap`() {
        val exitCode = executeWithExitTrap(JnksCommand(), arrayOf("--version"))
        assertEquals(ExitCode.SUCCESS.code, exitCode)
    }

    @Test
    fun `help flag returns exit code 0`() {
        val exitCode = executeWithExitTrap(JnksCommand(), arrayOf("--help"))
        assertEquals(ExitCode.SUCCESS.code, exitCode)
    }

    @Test
    fun `explicit ProgramResult preserves Jenkins build exit codes`() {
        val failingBuildCommand =
            object : CliktCommand(name = "jnks") {
                override fun run() {
                    throw ProgramResult(ExitCode.BUILD_FAILURE.code)
                }
            }

        assertEquals(ExitCode.BUILD_FAILURE.code, executeWithExitTrap(failingBuildCommand, emptyArray()))
    }

    @Test
    fun `JnksException maps cleanly to its domain exit code`() {
        val authFailCommand =
            object : CliktCommand(name = "jnks") {
                override fun run() {
                    throw AuthException("token origin mismatch")
                }
            }

        assertEquals(ExitCode.AUTH_FAILED.code, executeWithExitTrap(authFailCommand, emptyArray()))
    }

    @Test
    fun `unexpected runtime exception maps to exit code 15`() {
        val crashingCommand =
            object : CliktCommand(name = "jnks") {
                override fun run() {
                    error("boom")
                }
            }

        assertEquals(ExitCode.RUNTIME_ERROR.code, executeWithExitTrap(crashingCommand, emptyArray()))
    }

    @Test
    @Spec("RELEASE-03", "TRIGGER-08")
    fun `read-only edition omits run start and api while preserving read commands`() {
        val versionRes = JnksCommand(readOnly = true).test("--version")
        assertEquals(0, versionRes.statusCode)
        assertTrue(versionRes.stdout.contains("(read-only)"))

        assertEquals(ExitCode.USAGE_OR_VALIDATION.code, executeWithExitTrap(JnksCommand(readOnly = true), arrayOf("run", "start")))
        assertEquals(ExitCode.USAGE_OR_VALIDATION.code, executeWithExitTrap(JnksCommand(readOnly = true), arrayOf("api")))

        assertEquals(ExitCode.SUCCESS.code, executeWithExitTrap(JnksCommand(readOnly = true), arrayOf("run", "list", "--help")))
        assertEquals(ExitCode.SUCCESS.code, executeWithExitTrap(JnksCommand(readOnly = true), arrayOf("run", "view", "--help")))
        assertEquals(ExitCode.SUCCESS.code, executeWithExitTrap(JnksCommand(readOnly = true), arrayOf("run", "watch", "--help")))
        assertEquals(ExitCode.SUCCESS.code, executeWithExitTrap(JnksCommand(readOnly = true), arrayOf("job", "params", "--help")))
    }

    @Test
    @Spec("CLI-05", "TRIGGER-08")
    fun `companion SKILL doc covers consent, prompt injection, polling timeout, and exit codes`() {
        val skillFile =
            listOf(java.nio.file.Path.of("SKILL.md"), java.nio.file.Path.of("..", "SKILL.md"))
                .first { java.nio.file.Files.isRegularFile(it) }
        val text = java.nio.file.Files.readString(skillFile)
        assertTrue(text.contains("TRIGGER-08"), "SKILL.md must document explicit human consent (TRIGGER-08)")
        assertTrue(text.contains("--timeout"), "SKILL.md must document polling --timeout discipline")
        assertTrue(text.contains("untrusted"), "SKILL.md must warn about untrusted Jenkins outputs")
        assertTrue(text.contains("schema_version"), "SKILL.md must document --json schema_version")
    }

    @Test
    @Spec("CLI-05", "IO-01")
    fun `skill prints the repository SKILL doc byte for byte in both editions and help points to it`(
        @TempDir dir: Path,
    ) {
        val expected = Files.readAllBytes(listOf(Path.of("SKILL.md"), Path.of("..", "SKILL.md")).first(Files::isRegularFile))
        for (readOnly in listOf(false, true)) {
            val stdout = ByteArrayOutputStream()
            val deps = CliDependencies(rawOut = stdout, configDirProvider = { error("must not read the config") })
            assertEquals(ExitCode.SUCCESS.code, executeWithExitTrap(JnksCommand(deps, readOnly), arrayOf("skill")))
            assertContentEquals(expected, stdout.toByteArray())

            val file = dir.resolve("skills-$readOnly/jnks-jenkins-cli/SKILL.md")
            assertEquals(ExitCode.SUCCESS.code, executeWithExitTrap(JnksCommand(deps, readOnly), arrayOf("skill", "-o", "$file")))
            assertContentEquals(expected, Files.readAllBytes(file))

            assertTrue(JnksCommand(readOnly = readOnly).test("--help").stdout.contains("AI agents: run 'jnks skill' first"))
        }
    }

    @Test
    @Spec("CLI-04", "RELEASE-04")
    fun `powershell completion reflects full vs read-only subcommands cleanly`() {
        val fullRes = JnksCommand(readOnly = false).test(listOf("completion", "powershell"))
        assertEquals(0, fullRes.statusCode)
        assertTrue(fullRes.stdout.contains("Register-ArgumentCompleter -Native -CommandName 'jnks', 'jnks.exe'"))
        assertTrue(fullRes.stdout.contains("\$valueOptions = @{"))
        assertTrue(fullRes.stdout.contains("'--profile', '-P'"))
        assertTrue(fullRes.stdout.contains("'run start'"))
        assertTrue(fullRes.stdout.contains("'api'"))

        val roRes = JnksCommand(readOnly = true).test(listOf("completion", "powershell"))
        assertEquals(0, roRes.statusCode)
        assertTrue(roRes.stdout.contains("Register-ArgumentCompleter -Native -CommandName 'jnks', 'jnks.exe'"))
        assertTrue(roRes.stdout.contains("'run list'"))
        assertTrue(!roRes.stdout.contains("'run start'"))
        assertTrue(!roRes.stdout.contains("'api'"))
    }

    @Test
    @Spec("API-01")
    fun `api command rejects duplicate query keys with exit 10`() {
        val code =
            executeWithExitTrap(
                JnksCommand(readOnly = false),
                arrayOf("api", "/whoAmI/api/json", "--query", "tree=a", "--query", "tree=b"),
            )
        assertEquals(ExitCode.USAGE_OR_VALIDATION.code, code)
    }
}

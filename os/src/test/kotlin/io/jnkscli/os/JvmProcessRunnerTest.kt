package io.jnkscli.os

import io.jnkscli.core.model.RuntimeJnksException
import java.nio.file.Files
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
    fun `runWithInput streams UTF-8 stdin, handles broken pipe, and enforces timeout on large stdin`() {
        val payload = "line1-héllo-日本語\nline2-secret"
        val echoCmd =
            if (isWindows) {
                listOf("powershell", "-NoProfile", "-Command", "[Console]::Out.Write([Console]::In.ReadToEnd())")
            } else {
                listOf("cat")
            }
        val echoed = runner.runWithInput(echoCmd, stdin = payload, timeoutMillis = 5_000L)
        assertEquals(0, echoed.exitCode)
        assertEquals(payload, echoed.stdout)

        // Child exits immediately without reading large stdin (broken pipe must not fail parent).
        val largeStdin = "A".repeat(256 * 1024)
        val fastExitCmd =
            if (isWindows) {
                listOf("cmd", "/c", "exit /b 0")
            } else {
                listOf("sh", "-c", "exit 0")
            }
        val fastRes = runner.runWithInput(fastExitCmd, stdin = largeStdin, timeoutMillis = 5_000L)
        assertEquals(0, fastRes.exitCode)

        // Child blocks without reading a large stdin pipe: async writer allows timeoutMillis to fire.
        val blockCmd =
            if (isWindows) {
                listOf("powershell", "-NoProfile", "-Command", "Start-Sleep -Seconds 5")
            } else {
                listOf("sh", "-c", "sleep 5")
            }
        assertFailsWith<RuntimeJnksException> {
            runner.runWithInput(blockCmd, stdin = "B".repeat(512 * 1024), timeoutMillis = 200L)
        }
    }

    @Test
    fun `WindowsExecutableResolver skips CWD and resolves bare executables strictly from PATH`() {
        val tempDir = Files.createTempDirectory("jnks-win-exec")
        try {
            val cwdDir = Files.createDirectories(tempDir.resolve("repo"))
            val safeBinDir = Files.createDirectories(tempDir.resolve("bin"))
            Files.writeString(cwdDir.resolve("git.exe"), "malicious")
            val realGit = Files.writeString(safeBinDir.resolve("git.exe"), "legit")

            val env =
                mapOf(
                    "PATH" to ";.;${cwdDir.toAbsolutePath()};${safeBinDir.toAbsolutePath()}",
                    "PATHEXT" to ".exe;.cmd",
                    "SystemRoot" to """D:\WinSys""",
                )
            val resolved =
                WindowsExecutableResolver.resolveCommand(
                    command = listOf("git", "status"),
                    workingDir = cwdDir.toString(),
                    osName = "Windows 11",
                    env = env,
                )
            assertEquals(listOf(realGit.toAbsolutePath().normalize().toString(), "status"), resolved)

            // If binary only exists in CWD, resolver refuses rather than letting CreateProcessW hijack it.
            val cwdOnlyEnv = mapOf("PATH" to ";.;${cwdDir.toAbsolutePath()}", "PATHEXT" to ".EXE")
            assertFailsWith<RuntimeJnksException> {
                WindowsExecutableResolver.resolveCommand(
                    command = listOf("git", "status"),
                    workingDir = cwdDir.toString(),
                    osName = "Windows 11",
                    env = cwdOnlyEnv,
                )
            }

            // Explicit paths and non-Windows hosts pass through unchanged.
            assertEquals(
                listOf("git", "status"),
                WindowsExecutableResolver.resolveCommand(listOf("git", "status"), cwdDir.toString(), osName = "Linux", env = env),
            )
            val ps = WindowsExecutableResolver.resolveWindowsPowerShell(env)
            assertTrue(ps.endsWith("powershell.exe") && "WinSys" in ps, ps)
        } finally {
            tempDir.toFile().deleteRecursively()
        }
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
            assertFailsWith<RuntimeJnksException> {
                runner.run(sleepCmd, timeoutMillis = 150L)
            }
        assertTrue(timeoutEx.message.contains(expectedBinary))
        assertTrue(!timeoutEx.message.contains("secret-arg-xyz"))

        assertFailsWith<RuntimeJnksException> {
            runner.run(listOf("echo", "hi"), timeoutMillis = 0L)
        }
    }

    @Test
    fun `throws RuntimeJnksException on timeout or missing executable`() {
        val sleepCmd =
            if (isWindows) {
                listOf("powershell", "-NoProfile", "-Command", "Start-Sleep -Seconds 5")
            } else {
                listOf("sh", "-c", "sleep 5")
            }
        assertFailsWith<RuntimeJnksException> {
            runner.run(sleepCmd, timeoutMillis = 150L)
        }
        val missing =
            assertFailsWith<RuntimeJnksException> {
                runner.run(listOf("jnks-nonexistent-binary-xyz-12345"))
            }
        assertTrue(missing.message.contains("Failed to start"))
    }
}

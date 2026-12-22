package io.jnkscli.os

import io.jnkscli.core.model.RuntimeJnksException
import io.jnkscli.core.model.Spec
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Spec("AUTH-08", "CONFIG-04", "CLI-09", "RELEASE-05")
class WindowsExecutableResolverTest {
    @Test
    fun `prefers PATHEXT executable over extensionless POSIX shim in the same PATH directory`() {
        val tempDir = Files.createTempDirectory("jnks-win-pathext-pref")
        try {
            val binDir = Files.createDirectories(tempDir.resolve("bin"))
            Files.writeString(binDir.resolve("tool"), "#!/bin/sh\necho shim\n")
            val toolCmd = Files.writeString(binDir.resolve("tool.cmd"), "@echo off\r\n")

            val env =
                mapOf(
                    "PATH" to binDir.toAbsolutePath().toString(),
                    "PATHEXT" to ".exe;.cmd;.bat",
                )
            val resolved =
                WindowsExecutableResolver.resolveCommand(
                    command = listOf("tool", "--version"),
                    workingDir = tempDir.toString(),
                    osName = "Windows 11",
                    env = env,
                )
            assertEquals(listOf(toolCmd.toAbsolutePath().normalize().toString(), "--version"), resolved)
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `honors PATHEXT order and falls back to extensionless binary only when no PATHEXT match exists`() {
        val tempDir = Files.createTempDirectory("jnks-win-pathext-order")
        try {
            val binDir = Files.createDirectories(tempDir.resolve("bin"))
            Files.writeString(binDir.resolve("tool"), "#!/bin/sh\n")
            val toolExe = Files.writeString(binDir.resolve("tool.exe"), "exe")
            val toolCmd = Files.writeString(binDir.resolve("tool.cmd"), "cmd")

            val cmdFirstEnv =
                mapOf(
                    "PATH" to binDir.toAbsolutePath().toString(),
                    "PATHEXT" to ".cmd;.exe",
                )
            assertEquals(
                listOf(toolCmd.toAbsolutePath().normalize().toString()),
                WindowsExecutableResolver.resolveCommand(listOf("tool"), tempDir.toString(), osName = "Windows 11", env = cmdFirstEnv),
            )

            val exeFirstEnv =
                mapOf(
                    "PATH" to binDir.toAbsolutePath().toString(),
                    "PATHEXT" to ".exe;.cmd",
                )
            assertEquals(
                listOf(toolExe.toAbsolutePath().normalize().toString()),
                WindowsExecutableResolver.resolveCommand(listOf("tool"), tempDir.toString(), osName = "Windows 11", env = exeFirstEnv),
            )

            // Fallback to extensionless file when no PATHEXT candidate matches.
            val shimOnlyDir = Files.createDirectories(tempDir.resolve("shim-only"))
            val bareTool = Files.writeString(shimOnlyDir.resolve("onlybare"), "binary")
            val shimEnv =
                mapOf(
                    "PATH" to shimOnlyDir.toAbsolutePath().toString(),
                    "PATHEXT" to ".exe;.cmd",
                )
            assertEquals(
                listOf(bareTool.toAbsolutePath().normalize().toString(), "arg"),
                WindowsExecutableResolver.resolveCommand(listOf("onlybare", "arg"), tempDir.toString(), osName = "Windows 11", env = shimEnv),
            )
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `rejects CWD and relative dot hijacking and looks up Path, PathExt, and SystemRoot case-insensitively`() {
        val tempDir = Files.createTempDirectory("jnks-win-env-case")
        try {
            val cwdDir = Files.createDirectories(tempDir.resolve("untrusted-repo"))
            val safeDir = Files.createDirectories(tempDir.resolve("safe-bin"))
            Files.writeString(cwdDir.resolve("git.exe"), "malicious")
            val safeGit = Files.writeString(safeDir.resolve("git.cmd"), "legit")

            val mixedCaseEnv =
                mapOf(
                    "Path" to ";.;./;.\\;${cwdDir.toAbsolutePath()};${safeDir.toAbsolutePath()}",
                    "PathExt" to ".cmd;.exe",
                    "systemroot" to """E:\WinRoot""",
                )
            assertEquals(
                listOf(safeGit.toAbsolutePath().normalize().toString(), "rev-parse"),
                WindowsExecutableResolver.resolveCommand(
                    command = listOf("git", "rev-parse"),
                    workingDir = cwdDir.toString(),
                    osName = "Windows 11",
                    env = mixedCaseEnv,
                ),
            )

            val cwdOnlyEnv = mapOf("Path" to ";.;./;.\\;${cwdDir.toAbsolutePath()}", "PathExt" to ".EXE")
            assertFailsWith<RuntimeJnksException> {
                WindowsExecutableResolver.resolveCommand(
                    command = listOf("git", "status"),
                    workingDir = cwdDir.toString(),
                    osName = "Windows 11",
                    env = cwdOnlyEnv,
                )
            }

            val powerShell = WindowsExecutableResolver.resolveWindowsPowerShell(mixedCaseEnv)
            assertTrue(powerShell.endsWith("powershell.exe") && "WinRoot" in powerShell, powerShell)
            assertEquals("""E:\WinRoot""", WindowsExecutableResolver.lookupCaseInsensitive(mixedCaseEnv, "SYSTEMROOT"))
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `buildPowerShellCommand builds plaintext -Command argv and rejects double quotes`() {
        val env = mapOf("SystemRoot" to """D:\WinSys""")
        val script = $$"$ErrorActionPreference = 'Stop'\nWrite-Output 'ok'"
        val command = WindowsExecutableResolver.buildPowerShellCommand(script, env)

        assertEquals(5, command.size)
        assertTrue(command[0].endsWith("powershell.exe") && "WinSys" in command[0], command[0])
        assertEquals(listOf("-NoProfile", "-NonInteractive", "-Command", script), command.drop(1))

        assertFailsWith<IllegalArgumentException> {
            WindowsExecutableResolver.buildPowerShellCommand("Write-Output \"unsafe\"", env)
        }
    }

    @Test
    fun `prevents earlier PATH directory extensionless shim from shadowing later PATHEXT executable`() {
        val tempDir = Files.createTempDirectory("jnks-win-cross-dir")
        try {
            val dirA = Files.createDirectories(tempDir.resolve("dirA"))
            val dirB = Files.createDirectories(tempDir.resolve("dirB"))
            Files.writeString(dirA.resolve("tool"), "#!/bin/sh\necho shim\n")
            val realExe = Files.writeString(dirB.resolve("tool.exe"), "pe-binary")

            val env =
                mapOf(
                    "PATH" to "${dirA.toAbsolutePath()};${dirB.toAbsolutePath()}",
                    "PATHEXT" to ".exe;.cmd",
                )
            val resolved =
                WindowsExecutableResolver.resolveCommand(
                    command = listOf("tool", "--check"),
                    workingDir = tempDir.toString(),
                    osName = "Windows 11",
                    env = env,
                )
            assertEquals(listOf(realExe.toAbsolutePath().normalize().toString(), "--check"), resolved)
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `passes through unchanged on non-Windows hosts including Darwin and rejects UNC SystemRoot`() {
        for (nonWinOs in listOf("Darwin", "Mac OS X", "Linux")) {
            assertFalse(WindowsExecutableResolver.isWindows(nonWinOs), "Expected non-Windows for '$nonWinOs'")
            assertEquals(
                listOf("git", "status"),
                WindowsExecutableResolver.resolveCommand(
                    command = listOf("git", "status"),
                    workingDir = null,
                    osName = nonWinOs,
                    env = emptyMap(),
                ),
            )
        }
        assertTrue(WindowsExecutableResolver.isWindows("Windows 11"))

        for (uncRoot in listOf("""\\evil-smb\share""", "//evil-smb/share", """\/evil-smb\share""", """/\evil-smb/share""")) {
            val ps = WindowsExecutableResolver.resolveWindowsPowerShell(mapOf("SystemRoot" to uncRoot))
            assertTrue(ps.startsWith("""C:\Windows""") && ps.endsWith("powershell.exe"), "UNC SystemRoot '$uncRoot' must be rejected: $ps")
        }

        // Illegal Windows filename characters in a bare executable must fail cleanly with RuntimeJnksException.
        val tempDir = Files.createTempDirectory("jnks-win-illegal-name")
        try {
            val binDir = Files.createDirectories(tempDir.resolve("bin"))
            assertFailsWith<RuntimeJnksException> {
                WindowsExecutableResolver.resolveCommand(
                    command = listOf("bad*cmd"),
                    workingDir = tempDir.toString(),
                    osName = "Windows 11",
                    env = mapOf("PATH" to binDir.toAbsolutePath().toString()),
                )
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }
}

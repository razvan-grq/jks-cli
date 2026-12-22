package io.jnkscli.os

import io.jnkscli.core.model.DesktopNotification
import io.jnkscli.core.model.NotificationDeliveryResult
import io.jnkscli.core.model.ProcessResult
import io.jnkscli.core.model.ProcessRunner
import io.jnkscli.core.model.RuntimeJnksException
import io.jnkscli.core.model.Spec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

private class RecordingProcessRunner(
    private val responder: (List<String>, String?, Long) -> ProcessResult = { _, _, _ -> ProcessResult(0, "", "") },
) : ProcessRunner {
    data class Call(
        val command: List<String>,
        val stdin: String?,
        val timeoutMillis: Long,
    )

    val calls: MutableList<Call> = mutableListOf()

    override fun run(
        command: List<String>,
        workingDir: String?,
        timeoutMillis: Long,
    ): ProcessResult {
        calls += Call(command, null, timeoutMillis)
        return responder(command, null, timeoutMillis)
    }

    override fun runWithInput(
        command: List<String>,
        stdin: String,
        workingDir: String?,
        timeoutMillis: Long,
    ): ProcessResult {
        calls += Call(command, stdin, timeoutMillis)
        return responder(command, stdin, timeoutMillis)
    }
}

class DesktopNotifiersTest {
    @Test
    @Spec("CLI-09", "RELEASE-05")
    fun `payload encoder strips controls bidi chars line separators surrogates and bounds code points`() {
        val dirty = "  a\u0007b\t\nc\r\nd\u001Be\u007Ff\u009Bg\u202Eh\u2066i\u200Ej\u2028k\u2029l\u061Cm\uD800n  "
        assertEquals("ab c defghij k lmn", NotificationPayloadEncoder.sanitizePlainText(dirty, 100))
        assertEquals("", NotificationPayloadEncoder.sanitizePlainText("hello", 0))
        assertEquals("\u2026", NotificationPayloadEncoder.sanitizePlainText("hello", 1))
        assertEquals("🚀🚀\u2026", NotificationPayloadEncoder.sanitizePlainText("🚀🚀🚀🚀", 3))
        assertEquals(
            "&lt;b&gt;&amp;&quot;&apos;",
            NotificationPayloadEncoder.escapeXmlMarkup("<b>&\"'"),
        )
        assertEquals(
            "\"a\\\\b\\\"c\"",
            NotificationPayloadEncoder.escapeGVariantString("""a\b"c"""),
        )
    }

    @Test
    @Spec("CLI-09", "RELEASE-05")
    fun `MacOsDesktopNotifier passes title and body strictly via argv without script interpolation`() {
        val runner = RecordingProcessRunner()
        val adapter = MacOsDesktopNotifier(runner)
        val body = """-flag "quote" 'apos' \ $(id) <b>&tag</b>"""

        val res = adapter.send(DesktopNotification("Jenkins CLI", body), timeoutMillis = 1_500L)
        assertEquals(NotificationDeliveryResult.Delivered, res)
        assertEquals(1, runner.calls.size)
        val call = runner.calls.single()
        assertEquals("/usr/bin/osascript", call.command.first())
        assertEquals(1_500L, call.timeoutMillis)
        val sepIndex = call.command.indexOf("--")
        assertTrue(sepIndex > 0)
        // Script source before `--` must never contain user/body payload.
        assertTrue(call.command.subList(0, sepIndex).none { it.contains("$(id)") || it.contains("quote") })
        assertEquals(listOf("Jenkins CLI", body), call.command.subList(sepIndex + 1, call.command.size))
    }

    @Test
    @Spec("CLI-09", "RELEASE-05")
    fun `LinuxDesktopNotifier checks session env, escapes markup, disables actions, and never retries`() {
        // Headless Linux: no process spawned.
        val headlessRunner = RecordingProcessRunner()
        val headless = LinuxDesktopNotifier(headlessRunner, env = emptyMap(), executableLookup = { "/usr/bin/notify-send" })
        assertEquals(NotificationDeliveryResult.Unavailable, headless.send(DesktopNotification("Jenkins CLI", "ok")))
        assertTrue(headlessRunner.calls.isEmpty())

        // notify-send available: single call with `--` and XML-escaped body.
        val notifyRunner = RecordingProcessRunner()
        val notify =
            LinuxDesktopNotifier(
                processRunner = notifyRunner,
                env = mapOf("DBUS_SESSION_BUS_ADDRESS" to "unix:path=/run/user/1000/bus"),
                executableLookup = { name -> if (name == "notify-send") "/usr/bin/notify-send" else "/usr/bin/gdbus" },
            )
        assertEquals(
            NotificationDeliveryResult.Delivered,
            notify.send(DesktopNotification("Jenkins CLI", "a<b>&c"), timeoutMillis = 1_800L),
        )
        assertEquals(
            listOf("/usr/bin/notify-send", "--app-name=Jenkins CLI", "--", "Jenkins CLI", "a&lt;b&gt;&amp;c"),
            notifyRunner.calls.single().command,
        )

        // notify-send passes --icon=<path> when jnks-logo.png exists.
        val iconRunner = RecordingProcessRunner()
        val fakeIcon = java.nio.file.Path.of("/opt/jnks/jnks-logo.png")
        val iconNotify =
            LinuxDesktopNotifier(
                processRunner = iconRunner,
                env = mapOf("DISPLAY" to ":0"),
                executableLookup = { name -> if (name == "notify-send") "/usr/bin/notify-send" else null },
                iconPathResolver = { fakeIcon },
            )
        assertEquals(NotificationDeliveryResult.Delivered, iconNotify.send(DesktopNotification("Jenkins CLI", "ok")))
        assertEquals(
            listOf("/usr/bin/notify-send", "--app-name=Jenkins CLI", "--icon=$fakeIcon", "--", "Jenkins CLI", "ok"),
            iconRunner.calls.single().command,
        )

        // notify-send failure is NOT retried via gdbus.
        val failingNotifyRunner = RecordingProcessRunner { _, _, _ -> ProcessResult(1, "", "dbus error secret-xyz") }
        val failingNotify =
            LinuxDesktopNotifier(
                processRunner = failingNotifyRunner,
                env = mapOf("DISPLAY" to ":0"),
                executableLookup = { name -> if (name == "notify-send") "/usr/bin/notify-send" else "/usr/bin/gdbus" },
            )
        val failRes = failingNotify.send(DesktopNotification("Jenkins CLI", "ok"))
        assertIs<NotificationDeliveryResult.Failed>(failRes)
        assertFalse(failRes.reason.contains("secret-xyz"))
        assertEquals(1, failingNotifyRunner.calls.size)

        // Whitespace-only session env var is treated as headless.
        val wsHeadless = LinuxDesktopNotifier(headlessRunner, env = mapOf("DISPLAY" to "   "), executableLookup = { "/usr/bin/notify-send" })
        assertEquals(NotificationDeliveryResult.Unavailable, wsHeadless.send(DesktopNotification("Jenkins CLI", "ok")))
        assertTrue(headlessRunner.calls.isEmpty())

        // Fallback to gdbus when notify-send is absent: exact positional args, empty actions [], escaped GVariant + XML.
        val gdbusRunner = RecordingProcessRunner()
        val gdbus =
            LinuxDesktopNotifier(
                processRunner = gdbusRunner,
                env = mapOf("WAYLAND_DISPLAY" to "wayland-0"),
                executableLookup = { name -> if (name == "gdbus") "/usr/bin/gdbus" else null },
            )
        assertEquals(
            NotificationDeliveryResult.Delivered,
            gdbus.send(DesktopNotification("Jenkins CLI", """x\y "<b>""")),
        )
        assertEquals(
            listOf(
                "/usr/bin/gdbus",
                "call",
                "--session",
                "--dest=org.freedesktop.Notifications",
                "--object-path=/org/freedesktop/Notifications",
                "--method=org.freedesktop.Notifications.Notify",
                "\"Jenkins CLI\"",
                "0",
                "\"\"",
                "\"Jenkins CLI\"",
                """"x\\y &quot;&lt;b&gt;"""",
                "[]",
                "{}",
                "5000",
            ),
            gdbusRunner.calls.single().command,
        )

        // findPosixExecutableOnPath skips empty, relative, non-executable files and directories.
        val tmpDir = java.nio.file.Files.createTempDirectory("jnks-path-test")
        try {
            if (tmpDir.fileSystem.supportedFileAttributeViews().contains("posix")) {
                val nonExec = java.nio.file.Files.writeString(tmpDir.resolve("tool"), "x")
                java.nio.file.Files.createDirectory(tmpDir.resolve("dirtool"))
                assertEquals(null, findPosixExecutableOnPath("dirtool", mapOf("PATH" to tmpDir.toString())))
                assertEquals(null, findPosixExecutableOnPath("tool", mapOf("PATH" to ":.:relative:${tmpDir}")))
                nonExec.toFile().setExecutable(true)
                assertEquals(nonExec.toString(), findPosixExecutableOnPath("tool", mapOf("PATH" to ":.:relative:${tmpDir}")))
            }
        } finally {
            tmpDir.toFile().deleteRecursively()
        }

        // Neither helper available.
        val missingRunner = RecordingProcessRunner()
        val missing = LinuxDesktopNotifier(missingRunner, env = mapOf("DISPLAY" to ":0"), executableLookup = { null })
        assertEquals(NotificationDeliveryResult.Unavailable, missing.send(DesktopNotification("Jenkins CLI", "ok")))
        assertTrue(missingRunner.calls.isEmpty())
    }

    @Test
    @Spec("CLI-09", "RELEASE-05")
    fun `WindowsDesktopNotifier uses static script with stdin and XML DOM CreateTextNode`() {
        val runner = RecordingProcessRunner()
        val adapter = WindowsDesktopNotifier(runner, env = mapOf("SystemRoot" to """D:\Win"""))
        val body = """<toast>$(whoami)</toast>"""
        val res = adapter.send(DesktopNotification("Jenkins CLI", body), timeoutMillis = 2_000L)
        assertEquals(NotificationDeliveryResult.Delivered, res)
        val call = runner.calls.single()
        assertTrue(call.command.first().endsWith("powershell.exe"))
        assertTrue(call.command.contains("-NoProfile"))
        assertTrue(call.command.contains("-NonInteractive"))
        val script = call.command.last()
        assertTrue(script.startsWith("\$ErrorActionPreference = 'Stop'"), script)
        assertFalse('"' in script, "Toast PowerShell script must not contain double quotes")
        assertTrue(script.contains("StreamReader([Console]::OpenStandardInput(), [System.Text.Encoding]::UTF8)"))
        assertTrue(script.contains("CreateTextNode"))
        assertFalse(script.contains("whoami"))
        assertFalse(script.contains("<toast>"))
        assertTrue(script.contains("appLogoOverride"))
        assertEquals("Jenkins CLI\n$body\n\n", call.stdin)

        // Icon URI is passed on the third stdin line when logo exists.
        val iconWinRunner = RecordingProcessRunner()
        val winIcon = java.nio.file.Files.createTempFile("jnks-logo", ".png")
        try {
            val winWithIcon =
                WindowsDesktopNotifier(
                    processRunner = iconWinRunner,
                    env = mapOf("SystemRoot" to """C:\Windows"""),
                    iconPathResolver = { winIcon },
                )
            assertEquals(NotificationDeliveryResult.Delivered, winWithIcon.send(DesktopNotification("Jenkins CLI", "ok")))
            assertEquals("Jenkins CLI\nok\n${winIcon.toUri().toASCIIString()}\n", iconWinRunner.calls.single().stdin)
        } finally {
            java.nio.file.Files.deleteIfExists(winIcon)
        }

        // Non-zero exit and relative SystemRoot fallback.
        val failingWin = WindowsDesktopNotifier(RecordingProcessRunner { _, _, _ -> ProcessResult(1, "", "win-secret") }, env = mapOf("SystemRoot" to "relative\\dir"))
        val winFail = failingWin.send(DesktopNotification("Jenkins CLI", "ok"))
        assertIs<NotificationDeliveryResult.Failed>(winFail)
        assertFalse(winFail.reason.contains("win-secret"))
        assertTrue(WindowsExecutableResolver.resolveWindowsPowerShell(mapOf("SystemRoot" to "relative\\dir")).startsWith("C:\\Windows"))
    }

    @Test
    @Spec("CLI-09", "RELEASE-05")
    fun `resolveWindowsIconPath looks up LOCALAPPDATA case-insensitively`() {
        val tempDir = java.nio.file.Files.createTempDirectory("jnks-win-icon")
        try {
            assertEquals(null, resolveWindowsIconPath(mapOf("LocalAppData" to tempDir.toString())))
            val logo =
                java.nio.file.Files.createDirectories(tempDir.resolve("Programs").resolve("jnks"))
                    .resolve("jnks-logo.png")
            java.nio.file.Files.writeString(logo, "png-bytes")

            assertEquals(logo, resolveWindowsIconPath(mapOf("LocalAppData" to tempDir.toString())))
            assertEquals(logo, resolveWindowsIconPath(mapOf("localappdata" to tempDir.toString())))
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    @Spec("CLI-09", "RELEASE-05")
    fun `Windows toast PowerShell script parses and builds escaped WinRT XML without showing a toast`() {
        if (KeychainPlatform.detect() != KeychainPlatform.WINDOWS) return

        val recording = RecordingProcessRunner()
        WindowsDesktopNotifier(recording, env = mapOf("SystemRoot" to """C:\Windows"""))
            .send(DesktopNotification("Jenkins CLI", "ok"))
        val toastScript = recording.calls.single().command.last()

        val parseScript =
            $$"""
            $ErrorActionPreference = 'Stop'
            $reader = New-Object System.IO.StreamReader([Console]::OpenStandardInput(), [System.Text.Encoding]::UTF8)
            $src = $reader.ReadToEnd()
            $tokens = $null
            $errors = $null
            [void][System.Management.Automation.Language.Parser]::ParseInput($src, [ref]$tokens, [ref]$errors)
            if ($errors.Count -gt 0) {
                $errors | ForEach-Object { [Console]::Error.WriteLine($_.Message) }
                exit 1
            }
            """.trimIndent()
        val runner = JvmProcessRunner()
        val result =
            runner.runWithInput(
                command = WindowsExecutableResolver.buildPowerShellCommand(parseScript),
                stdin = toastScript,
                timeoutMillis = 10_000L,
            )
        assertEquals(0, result.exitCode, "PowerShell parser reported syntax errors: ${result.stderr}")

        // Also exercise the real WinRT XML DOM construction portion (before CreateToastNotifier) without showing any toast.
        val notifierMarker = $$"$notifier ="
        val markerIdx = toastScript.indexOf(notifierMarker)
        assertTrue(markerIdx > 0, "Expected CreateToastNotifier block in TOAST_SCRIPT")
        val xmlBuildScript = toastScript.substring(0, markerIdx) + $$"[Console]::Out.Write($xml.GetXml())"
        val maliciousBody = """<toast>$(whoami)</toast>"""
        val xmlResult =
            runner.runWithInput(
                command = WindowsExecutableResolver.buildPowerShellCommand(xmlBuildScript),
                stdin = "Jenkins CLI\n$maliciousBody\n\n",
                timeoutMillis = 10_000L,
            )
        assertEquals(0, xmlResult.exitCode, "WinRT XML DOM construction failed: ${xmlResult.stderr}")
        assertTrue("<text>Jenkins CLI</text>" in xmlResult.stdout, xmlResult.stdout)
        assertTrue("<text>&lt;toast&gt;$(whoami)&lt;/toast&gt;</text>" in xmlResult.stdout, xmlResult.stdout)
        assertFalse(maliciousBody in xmlResult.stdout, xmlResult.stdout)
        assertFalse("<image" in xmlResult.stdout, xmlResult.stdout)
    }

    @Test
    @Spec("CLI-09", "RELEASE-05")
    fun `PlatformDesktopNotifier handles all host platforms and process runner exceptions`() {
        val unsupported = PlatformDesktopNotifier.forHost(RecordingProcessRunner(), osName = "Plan9")
        assertEquals(NotificationDeliveryResult.Unavailable, unsupported.send(DesktopNotification("Jenkins CLI", "ok")))

        val macRunner = RecordingProcessRunner { _, _, _ -> ProcessResult(1, "", "mac-secret") }
        val macFail = PlatformDesktopNotifier.forHost(macRunner, osName = "Mac OS X").send(DesktopNotification("Jenkins CLI", "ok"))
        assertIs<NotificationDeliveryResult.Failed>(macFail)
        assertFalse(macFail.reason.contains("mac-secret"))
        assertEquals("/usr/bin/osascript", macRunner.calls.single().command.first())

        val linuxRunner = RecordingProcessRunner()
        assertEquals(
            NotificationDeliveryResult.Unavailable,
            PlatformDesktopNotifier.forHost(linuxRunner, osName = "Linux", env = emptyMap()).send(DesktopNotification("Jenkins CLI", "ok")),
        )

        val winRunner = RecordingProcessRunner()
        assertEquals(
            NotificationDeliveryResult.Delivered,
            PlatformDesktopNotifier.forHost(winRunner, osName = "Windows 11", env = mapOf("SystemRoot" to """C:\Windows""")).send(DesktopNotification("Jenkins CLI", "ok")),
        )

        val throwingRunner =
            RecordingProcessRunner { _, _, _ ->
                throw RuntimeJnksException("timed out")
            }
        val mac = MacOsDesktopNotifier(throwingRunner)
        assertIs<NotificationDeliveryResult.Failed>(mac.send(DesktopNotification("Jenkins CLI", "ok")))
        assertIs<NotificationDeliveryResult.Failed>(mac.send(DesktopNotification("Jenkins CLI", "ok"), timeoutMillis = 0L))
    }

    @Test
    @Spec("RELEASE-05")
    fun `JvmProcessRunner reaps timed-out helper subprocess and descendants cleanly`() {
        val isWindows = System.getProperty("os.name").lowercase().contains("win")
        val pidFile = java.nio.file.Files.createTempFile("jnks-reap-pid", ".txt")
        try {
            val cmd =
                if (isWindows) {
                    listOf(WindowsExecutableResolver.resolveWindowsPowerShell(), "-NoProfile", "-Command", "Start-Sleep -Seconds 10")
                } else {
                    listOf("sh", "-c", "sleep 10 & echo $! > '${pidFile.toAbsolutePath()}' && wait")
                }
            val runner = JvmProcessRunner()
            val threw =
                try {
                    runner.run(cmd, timeoutMillis = 200L)
                    false
                } catch (_: RuntimeJnksException) {
                    true
                }
            assertTrue(threw)
            if (!isWindows) {
                val childPid = java.nio.file.Files.readString(pidFile).trim().toLongOrNull()
                if (childPid != null) {
                    val alive = ProcessHandle.of(childPid).map(ProcessHandle::isAlive).orElse(false)
                    assertFalse(alive, "Descendant sleep PID $childPid must be reaped after timeout")
                }
            }
        } finally {
            java.nio.file.Files.deleteIfExists(pidFile)
        }
    }
}

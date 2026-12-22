package io.jnkscli.os

import io.jnkscli.core.model.DesktopNotification
import io.jnkscli.core.model.DesktopNotifier
import io.jnkscli.core.model.NotificationDeliveryResult
import io.jnkscli.core.model.NotificationMessageFormatter
import io.jnkscli.core.model.ProcessResult
import io.jnkscli.core.model.ProcessRunner
import io.jnkscli.core.model.RuntimeJnksException
import io.jnkscli.core.model.Spec
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * Defense-in-depth payload encoding for desktop notification backends (`CLI-09`).
 * Strips control/bidi characters, bounds length, and encodes markup/GVariant literals per backend.
 */
@Spec("CLI-09")
internal object NotificationPayloadEncoder {
    private const val DEL = 0x7F
    private val C1_RANGE = 0x80..0x9F
    private val SURROGATES = 0xD800..0xDFFF
    private val BIDI_MARKS: Set<Int> = setOf(0x061C, 0x200E, 0x200F)
    private val UNICODE_LINE_SEPARATORS: Set<Int> = setOf(0x2028, 0x2029)
    private val BIDI_EMBEDDING = 0x202A..0x202E
    private val BIDI_ISOLATE = 0x2066..0x2069
    const val MAX_TITLE_CODE_POINTS: Int = 32
    const val MAX_BODY_CODE_POINTS: Int = 240

    fun sanitizePlainText(
        raw: String,
        maxCodePoints: Int,
    ): String {
        val out = StringBuilder(raw.length)
        var lastWasBreak = false
        var i = 0
        while (i < raw.length) {
            val cp = raw.codePointAt(i)
            when {
                cp == '\t'.code || cp == '\n'.code || cp == '\r'.code || cp in UNICODE_LINE_SEPARATORS -> {
                    if (!lastWasBreak) {
                        out.append(' ')
                        lastWasBreak = true
                    }
                }
                isUnsafeControl(cp) -> Unit
                else -> {
                    out.appendCodePoint(cp)
                    lastWasBreak = false
                }
            }
            i += Character.charCount(cp)
        }
        return boundCodePoints(out.toString().trim(), maxCodePoints)
    }

    fun escapeXmlMarkup(text: String): String =
        buildString(text.length) {
            for (ch in text) {
                when (ch) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\'' -> append("&apos;")
                    else -> append(ch)
                }
            }
        }

    fun escapeGVariantString(text: String): String =
        buildString(text.length + 2) {
            append('"')
            for (ch in text) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    else -> append(ch)
                }
            }
            append('"')
        }

    private fun isUnsafeControl(cp: Int): Boolean =
        cp < 0x20 ||
            cp == DEL ||
            cp in C1_RANGE ||
            cp in SURROGATES ||
            cp in BIDI_MARKS ||
            cp in BIDI_EMBEDDING ||
            cp in BIDI_ISOLATE

    private fun boundCodePoints(
        text: String,
        maxCodePoints: Int,
    ): String {
        if (maxCodePoints <= 0) return ""
        val count = text.codePointCount(0, text.length)
        if (count <= maxCodePoints) return text
        if (maxCodePoints == 1) return "\u2026"
        return text.substring(0, text.offsetByCodePoints(0, maxCodePoints - 1)) + "\u2026"
    }
}

private fun sanitizeNotification(notification: DesktopNotification): Pair<String, String> {
    val title = NotificationPayloadEncoder.sanitizePlainText(notification.title, NotificationPayloadEncoder.MAX_TITLE_CODE_POINTS).ifEmpty { NotificationMessageFormatter.FIXED_TITLE }
    val body = NotificationPayloadEncoder.sanitizePlainText(notification.body, NotificationPayloadEncoder.MAX_BODY_CODE_POINTS).ifEmpty { "Build completed" }
    return title to body
}

private fun executeNotificationCommand(
    processRunner: ProcessRunner,
    command: List<String>,
    timeoutMillis: Long,
    stdin: String? = null,
    backendName: String,
): NotificationDeliveryResult {
    if (timeoutMillis <= 0L) {
        return NotificationDeliveryResult.Failed("$backendName deadline exhausted")
    }
    val result: ProcessResult =
        try {
            if (stdin != null) {
                processRunner.runWithInput(command, stdin = stdin, timeoutMillis = timeoutMillis)
            } else {
                processRunner.run(command, timeoutMillis = timeoutMillis)
            }
        } catch (e: RuntimeJnksException) {
            return NotificationDeliveryResult.Failed("$backendName failed: ${e.message}")
        }
    return if (result.exitCode == 0) {
        NotificationDeliveryResult.Delivered
    } else {
        NotificationDeliveryResult.Failed("$backendName exited with ${result.exitCode}")
    }
}

/**
 * macOS desktop notification adapter using `/usr/bin/osascript` (`CLI-09`, `RELEASE-05`).
 * Passes title and body strictly through `on run argv` so payload text is never interpolated into AppleScript.
 */
@Spec("CLI-09", "RELEASE-05")
internal class MacOsDesktopNotifier(
    private val processRunner: ProcessRunner,
) : DesktopNotifier {
    override fun send(
        notification: DesktopNotification,
        timeoutMillis: Long,
    ): NotificationDeliveryResult {
        val (title, body) = sanitizeNotification(notification)
        val command =
            listOf(
                OSASCRIPT_BIN,
                "-e",
                "on run argv",
                "-e",
                "display notification (item 2 of argv) with title (item 1 of argv)",
                "-e",
                "end run",
                "--",
                title,
                body,
            )
        return executeNotificationCommand(
            processRunner = processRunner,
            command = command,
            timeoutMillis = timeoutMillis,
            backendName = "osascript",
        )
    }

    private companion object {
        const val OSASCRIPT_BIN = "/usr/bin/osascript"
    }
}

/**
 * Linux desktop notification adapter (`CLI-09`, `RELEASE-05`).
 * Checks for an active desktop session, resolves `notify-send` or `gdbus` strictly before invoking
 * (never retrying a failed submission), disables clickable actions, and XML-escapes body text for markup safety.
 */
@Spec("CLI-09", "RELEASE-05")
internal class LinuxDesktopNotifier(
    private val processRunner: ProcessRunner,
    private val env: Map<String, String> = System.getenv(),
    private val executableLookup: (String) -> String? = { name -> findPosixExecutableOnPath(name, env) },
    private val iconPathResolver: () -> Path? = { resolveLinuxIconPath(env) },
) : DesktopNotifier {
    override fun send(
        notification: DesktopNotification,
        timeoutMillis: Long,
    ): NotificationDeliveryResult {
        if (!hasDesktopSession()) {
            return NotificationDeliveryResult.Unavailable
        }
        val (title, body) = sanitizeNotification(notification)
        val escapedBody = NotificationPayloadEncoder.escapeXmlMarkup(body)
        val iconPath = iconPathResolver()?.toString()?.takeIf(::isSafeIconPathString)

        val notifySend = executableLookup(NOTIFY_SEND_BIN)
        if (notifySend != null) {
            val command =
                buildList {
                    add(notifySend)
                    add("--app-name=${NotificationMessageFormatter.FIXED_TITLE}")
                    if (iconPath != null) add("--icon=$iconPath")
                    add("--")
                    add(title)
                    add(escapedBody)
                }
            return executeNotificationCommand(
                processRunner = processRunner,
                command = command,
                timeoutMillis = timeoutMillis,
                backendName = NOTIFY_SEND_BIN,
            )
        }

        val gdbus = executableLookup(GDBUS_BIN) ?: return NotificationDeliveryResult.Unavailable
        val command =
            listOf(
                gdbus,
                "call",
                "--session",
                "--dest=org.freedesktop.Notifications",
                "--object-path=/org/freedesktop/Notifications",
                "--method=org.freedesktop.Notifications.Notify",
                NotificationPayloadEncoder.escapeGVariantString(NotificationMessageFormatter.FIXED_TITLE),
                "0",
                NotificationPayloadEncoder.escapeGVariantString(iconPath.orEmpty()),
                NotificationPayloadEncoder.escapeGVariantString(title),
                NotificationPayloadEncoder.escapeGVariantString(escapedBody),
                "[]",
                "{}",
                DEFAULT_EXPIRE_MILLIS_STR,
            )
        return executeNotificationCommand(
            processRunner = processRunner,
            command = command,
            timeoutMillis = timeoutMillis,
            backendName = GDBUS_BIN,
        )
    }

    private fun hasDesktopSession(): Boolean =
        SESSION_ENV_VARS.any { key -> !env[key].isNullOrBlank() }

    private companion object {
        const val NOTIFY_SEND_BIN = "notify-send"
        const val GDBUS_BIN = "gdbus"
        const val DEFAULT_EXPIRE_MILLIS_STR = "5000"
        val SESSION_ENV_VARS: List<String> = listOf("DBUS_SESSION_BUS_ADDRESS", "DISPLAY", "WAYLAND_DISPLAY")
    }
}

/**
 * Windows desktop notification adapter using WinRT ToastNotificationManager via PowerShell (`CLI-09`, `RELEASE-05`).
 * Streams title and body over stdin and inserts them via XML DOM `CreateTextNode` — zero script or XML interpolation.
 */
@Spec("CLI-09", "RELEASE-05")
internal class WindowsDesktopNotifier(
    private val processRunner: ProcessRunner,
    private val env: Map<String, String> = System.getenv(),
    private val iconPathResolver: () -> Path? = { resolveWindowsIconPath(env) },
) : DesktopNotifier {
    override fun send(
        notification: DesktopNotification,
        timeoutMillis: Long,
    ): NotificationDeliveryResult {
        val (title, body) = sanitizeNotification(notification)
        val iconUri = iconPathResolver()?.let { runCatching { it.toUri().toASCIIString() }.getOrNull() }.orEmpty()
        val command = WindowsExecutableResolver.buildPowerShellCommand(TOAST_SCRIPT, env)
        return executeNotificationCommand(
            processRunner = processRunner,
            command = command,
            timeoutMillis = timeoutMillis,
            stdin = listOf(title, body, iconUri).joinToString(separator = "\n", postfix = "\n"),
            backendName = "powershell",
        )
    }

    private companion object {
        val TOAST_SCRIPT: String =
            $$"""
            $ErrorActionPreference = 'Stop'
            $reader = New-Object System.IO.StreamReader([Console]::OpenStandardInput(), [System.Text.Encoding]::UTF8)
            $title = $reader.ReadLine()
            $body = $reader.ReadLine()
            $iconUri = $reader.ReadLine()
            if ($null -eq $title) { $title = 'Jenkins CLI' }
            if ($null -eq $body) { $body = '' }
            [Windows.UI.Notifications.ToastNotificationManager, Windows.UI.Notifications, ContentType = WindowsRuntime] > $null
            [Windows.Data.Xml.Dom.XmlDocument, Windows.Data.Xml.Dom.XmlDocument, ContentType = WindowsRuntime] > $null
            $xml = New-Object Windows.Data.Xml.Dom.XmlDocument
            $toast = $xml.CreateElement('toast')
            $visual = $xml.CreateElement('visual')
            $binding = $xml.CreateElement('binding')
            $binding.SetAttribute('template', 'ToastGeneric')
            $text1 = $xml.CreateElement('text')
            $text1.AppendChild($xml.CreateTextNode($title)) > $null
            $text2 = $xml.CreateElement('text')
            $text2.AppendChild($xml.CreateTextNode($body)) > $null
            $binding.AppendChild($text1) > $null
            $binding.AppendChild($text2) > $null
            if (-not [string]::IsNullOrWhiteSpace($iconUri)) {
                $image = $xml.CreateElement('image')
                $image.SetAttribute('placement', 'appLogoOverride')
                $image.SetAttribute('src', $iconUri)
                $binding.AppendChild($image) > $null
            }
            $visual.AppendChild($binding) > $null
            $toast.AppendChild($visual) > $null
            $xml.AppendChild($toast) > $null
            $notifier = [Windows.UI.Notifications.ToastNotificationManager]::CreateToastNotifier('{1AC14E77-02E7-4E5D-B744-2EB1AE5198B7}\WindowsPowerShell\v1.0\powershell.exe')
            $notification = [Windows.UI.Notifications.ToastNotification]::new($xml)
            $notifier.Show($notification)
            """.trimIndent()
    }
}

internal data object UnsupportedDesktopNotifier : DesktopNotifier {
    override fun send(
        notification: DesktopNotification,
        timeoutMillis: Long,
    ): NotificationDeliveryResult = NotificationDeliveryResult.Unavailable
}

/**
 * Selects the local OS desktop notification adapter (`CLI-09`, `RELEASE-05`).
 * Instantiated only when the user explicitly opts in via `--notify` on `jnks run watch`.
 */
@Spec("CLI-09", "RELEASE-05")
class PlatformDesktopNotifier(
    private val delegate: DesktopNotifier,
) : DesktopNotifier by delegate {
    companion object {
        fun forHost(
            processRunner: ProcessRunner = JvmProcessRunner(),
            osName: String = System.getProperty("os.name").orEmpty(),
            env: Map<String, String> = System.getenv(),
        ): PlatformDesktopNotifier =
            PlatformDesktopNotifier(
                delegate =
                    when (KeychainPlatform.detect(osName)) {
                        KeychainPlatform.MACOS -> MacOsDesktopNotifier(processRunner)
                        KeychainPlatform.LINUX -> LinuxDesktopNotifier(processRunner, env)
                        KeychainPlatform.WINDOWS -> WindowsDesktopNotifier(processRunner, env)
                        KeychainPlatform.UNSUPPORTED -> UnsupportedDesktopNotifier
                    },
            )
    }
}

internal fun findPosixExecutableOnPath(
    name: String,
    env: Map<String, String>,
): String? =
    env["PATH"].orEmpty()
        .splitToSequence(File.pathSeparatorChar)
        .map(String::trim)
        .filter { it.isNotEmpty() && it != "." }
        .mapNotNull { dir -> runCatching { Path.of(dir) }.getOrNull() }
        .filter(Path::isAbsolute)
        .map { dirPath -> dirPath.resolve(name) }
        .firstOrNull { candidate -> Files.isRegularFile(candidate) && Files.isExecutable(candidate) }
        ?.toString()

internal fun resolveLinuxIconPath(env: Map<String, String>): Path? {
    val xdg = env["XDG_DATA_HOME"]?.takeIf(String::isNotBlank)?.let { runCatching { Path.of(it) }.getOrNull() }?.takeIf(Path::isAbsolute)
    val base =
        xdg ?: env["HOME"]?.takeIf(String::isNotBlank)?.let { runCatching { Path.of(it) }.getOrNull() }?.takeIf(Path::isAbsolute)?.resolve(".local/share")
            ?: return null
    val candidate = base.resolve("jnks").resolve(LOGO_FILE_NAME)
    return candidate.takeIf(Files::isRegularFile)
}

internal fun resolveWindowsIconPath(env: Map<String, String>): Path? {
    val localAppData =
        WindowsExecutableResolver.lookupCaseInsensitive(env, "LOCALAPPDATA")
            ?.takeIf(String::isNotBlank)
            ?.let { runCatching { Path.of(it) }.getOrNull() }
            ?.takeIf(Path::isAbsolute)
            ?: return null
    val candidate = localAppData.resolve("Programs").resolve("jnks").resolve(LOGO_FILE_NAME)
    return candidate.takeIf(Files::isRegularFile)
}

private fun isSafeIconPathString(path: String): Boolean =
    path.isNotEmpty() && path.none { it.code < 0x20 || it.code == 0x7F }

private const val LOGO_FILE_NAME = "jnks-logo.png"

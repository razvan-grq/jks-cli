package io.jnkscli.os

import io.jnkscli.core.model.RuntimeJnksException
import io.jnkscli.core.model.Spec
import java.nio.file.Path
import kotlin.io.path.isRegularFile

/**
 * Resolves bare executable names on Windows strictly against `%PATH%`, skipping empty, relative `.`,
 * and working-directory entries so `CreateProcessW` cannot be hijacked by a malicious binary placed
 * in an untrusted repository directory (`AUTH-08`, `CONFIG-04`), and builds safe Windows PowerShell
 * `-Command` invocations (`CLI-09`, `RELEASE-05`).
 */
@Spec("AUTH-08", "CONFIG-04", "CLI-09", "RELEASE-05")
internal object WindowsExecutableResolver {
    private val DEFAULT_PATHEXT: List<String> = listOf(".COM", ".EXE", ".BAT", ".CMD")
    private val RELATIVE_DOT_ENTRIES: Set<String> = setOf(".", "./", """.\""")

    fun resolveCommand(
        command: List<String>,
        workingDir: String?,
        osName: String = System.getProperty("os.name").orEmpty(),
        env: Map<String, String> = System.getenv(),
    ): List<String> {
        if (command.isEmpty() || !isWindows(osName)) return command
        val executable = command.first()
        if (!isBareExecutable(executable)) return command
        val resolved = resolveOnWindowsPath(executable, workingDir, env)
        return listOf(resolved.toString()) + command.drop(1)
    }

    fun resolveWindowsPowerShell(
        env: Map<String, String> = System.getenv(),
    ): String {
        val candidate =
            lookupCaseInsensitive(env, "SystemRoot")
                ?.trim()
                ?.takeIf(String::isNotEmpty)
        val systemRoot = candidate?.takeIf(::isSafeLocalSystemRoot) ?: """C:\Windows"""
        return Path.of(systemRoot, "System32", "WindowsPowerShell", "v1.0", "powershell.exe").toString()
    }

    /**
     * Builds a plaintext Windows PowerShell `-Command` invocation using single-quoted scripts.
     * Refuses double quotes so Win32/PowerShell command-line parsing cannot silently strip them,
     * while avoiding `-EncodedCommand` heuristics in corporate EDR tools.
     */
    fun buildPowerShellCommand(
        script: String,
        env: Map<String, String> = System.getenv(),
    ): List<String> {
        require('"' !in script) {
            "PowerShell -Command scripts must not contain double quotes (use single quotes to avoid Win32/PowerShell quote stripping)"
        }
        return listOf(resolveWindowsPowerShell(env), "-NoProfile", "-NonInteractive", "-Command", script)
    }

    fun isWindows(osName: String): Boolean = KeychainPlatform.detect(osName) == KeychainPlatform.WINDOWS

    fun isBareExecutable(executable: String): Boolean =
        '/' !in executable && '\\' !in executable && ':' !in executable

    private fun isSafeLocalSystemRoot(raw: String): Boolean {
        if (raw.length >= 2 && isPathSeparator(raw[0]) && isPathSeparator(raw[1])) return false
        // Check both POSIX and Windows-style drive roots so cross-platform tests pass consistently.
        val isDriveRoot = raw.length >= 3 && raw[0].isLetter() && raw[1] == ':' && isPathSeparator(raw[2])
        return isDriveRoot || runCatching { Path.of(raw).isAbsolute }.getOrDefault(false)
    }

    private fun isPathSeparator(ch: Char): Boolean = ch == '\\' || ch == '/'

    private fun resolveOnWindowsPath(
        executable: String,
        workingDir: String?,
        env: Map<String, String>,
    ): Path {
        val excludedDirs = buildExcludedDirs(workingDir)
        val extensions = parsePathExtensions(env)
        val safeDirs =
            lookupCaseInsensitive(env, "PATH")
                .orEmpty()
                .splitToSequence(';')
                .mapNotNull { parseSafePathEntry(it, excludedDirs) }
                .toList()
        val hasKnownExt = extensions.any { ext -> executable.endsWith(ext, ignoreCase = true) }
        val primaryCandidates = if (hasKnownExt) listOf(executable) else extensions.map { ext -> "$executable$ext" }
        // Search all safe PATH dirs for PATHEXT matches first so an earlier dir's POSIX shim cannot shadow a real .exe/.cmd.
        val match =
            findInDirs(safeDirs, primaryCandidates)
                ?: if (hasKnownExt) null else findInDirs(safeDirs, listOf(executable))
        return match
            ?: throw RuntimeJnksException(
                "Failed to start '$executable': executable not found on PATH (working-directory lookup disabled on Windows)",
            )
    }

    private fun buildExcludedDirs(workingDir: String?): Set<Path> =
        buildSet {
            add(Path.of("").toAbsolutePath().normalize())
            if (workingDir != null) {
                runCatching { Path.of(workingDir).toAbsolutePath().normalize() }.getOrNull()?.let(::add)
            }
        }

    private fun parseSafePathEntry(
        rawEntry: String,
        excludedDirs: Set<Path>,
    ): Path? {
        val trimmed = rawEntry.trim().removeSurrounding("\"")
        if (trimmed.isEmpty() || trimmed in RELATIVE_DOT_ENTRIES) return null
        val path = runCatching { Path.of(trimmed) }.getOrNull() ?: return null
        if (!path.isAbsolute) return null
        val normalized = path.normalize()
        return normalized.takeUnless { dir -> excludedDirs.any { matchesPath(dir, it) } }
    }

    private fun matchesPath(
        left: Path,
        right: Path,
    ): Boolean = left.toString().equals(right.toString(), ignoreCase = true)

    private fun parsePathExtensions(env: Map<String, String>): List<String> {
        val raw = lookupCaseInsensitive(env, "PATHEXT").orEmpty()
        val parsed =
            raw.splitToSequence(';')
                .map(String::trim)
                .filter { it.startsWith('.') && it.length > 1 }
                .toList()
        return parsed.ifEmpty { DEFAULT_PATHEXT }
    }

    private fun findInDirs(
        dirs: List<Path>,
        candidateNames: List<String>,
    ): Path? = dirs.firstNotNullOfOrNull { dir -> findExecutableInDir(dir, candidateNames) }

    private fun findExecutableInDir(
        dir: Path,
        candidateNames: List<String>,
    ): Path? {
        for (name in candidateNames) {
            val candidate = runCatching { dir.resolve(name) }.getOrNull() ?: continue
            if (candidate.isRegularFile()) {
                return candidate
            }
        }
        return null
    }

    fun lookupCaseInsensitive(
        env: Map<String, String>,
        key: String,
    ): String? =
        env[key]
            ?: env.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value
}

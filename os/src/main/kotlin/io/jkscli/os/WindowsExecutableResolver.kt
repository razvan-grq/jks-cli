package io.jkscli.os

import io.jkscli.core.model.RuntimeJksException
import io.jkscli.core.model.Spec
import java.nio.file.Path
import kotlin.io.path.isRegularFile

/**
 * Resolves bare executable names on Windows strictly against `%PATH%`, skipping empty, relative `.`,
 * and working-directory entries so `CreateProcessW` cannot be hijacked by a malicious binary placed
 * in an untrusted repository directory (`AUTH-08`, `CONFIG-04`).
 */
@Spec("AUTH-08", "CONFIG-04")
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
            env.entries
                .firstOrNull { it.key.equals("SystemRoot", ignoreCase = true) }
                ?.value
                ?.trim()
                ?.takeIf(String::isNotEmpty)
        val systemRoot =
            candidate?.takeIf { raw ->
                // Check both POSIX and Windows-style drive/UNC roots so cross-platform tests pass consistently.
                runCatching { Path.of(raw).isAbsolute }.getOrDefault(false) ||
                    (raw.length >= 3 && raw[0].isLetter() && raw[1] == ':' && (raw[2] == '\\' || raw[2] == '/'))
            } ?: """C:\Windows"""
        return Path.of(systemRoot, "System32", "WindowsPowerShell", "v1.0", "powershell.exe").toString()
    }

    internal fun isWindows(osName: String): Boolean = "win" in osName.lowercase()

    internal fun isBareExecutable(executable: String): Boolean =
        '/' !in executable && '\\' !in executable && ':' !in executable

    private fun resolveOnWindowsPath(
        executable: String,
        workingDir: String?,
        env: Map<String, String>,
    ): Path {
        val excludedDirs = buildExcludedDirs(workingDir)
        val extensions = parsePathExtensions(env)
        val candidateNames = buildCandidateNames(executable, extensions)
        val pathVar = lookupCaseInsensitive(env, "PATH").orEmpty()

        for (rawEntry in pathVar.splitToSequence(';')) {
            val dir = parseSafePathEntry(rawEntry, excludedDirs) ?: continue
            val match = findExecutableInDir(dir, candidateNames)
            if (match != null) return match
        }
        throw RuntimeJksException(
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

    private fun buildCandidateNames(
        executable: String,
        extensions: List<String>,
    ): List<String> {
        val hasKnownExt = extensions.any { ext -> executable.endsWith(ext, ignoreCase = true) }
        return if (hasKnownExt) {
            listOf(executable)
        } else {
            buildList(extensions.size + 1) {
                add(executable)
                extensions.forEach { ext -> add("$executable$ext") }
            }
        }
    }

    private fun findExecutableInDir(
        dir: Path,
        candidateNames: List<String>,
    ): Path? {
        for (name in candidateNames) {
            val candidate = dir.resolve(name)
            if (candidate.isRegularFile()) {
                return candidate
            }
        }
        return null
    }

    private fun lookupCaseInsensitive(
        env: Map<String, String>,
        key: String,
    ): String? =
        env[key]
            ?: env.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value
}

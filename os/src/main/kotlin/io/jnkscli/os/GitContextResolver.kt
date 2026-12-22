package io.jnkscli.os

import io.jnkscli.core.model.GitContext
import io.jnkscli.core.model.ProcessRunner
import io.jnkscli.core.model.RuntimeJnksException
import io.jnkscli.core.model.Spec
import io.jnkscli.core.text.trimmedOrNull
import java.net.URI
import java.net.URISyntaxException
import java.nio.file.Path

/**
 * Resolves git repository context for profile/job/branch inference (`CONFIG-04`):
 * - Normalizes remote URL (`origin` or sole remote; exits 10 if multiple remotes exist without `origin`).
 * - Resolves local branch name (`git branch --show-current`; detects detached HEAD cleanly).
 * - Checks `@{u}` divergence and returns a one-line stderr warning without auto-following `@{u}`.
 */
@Spec("CONFIG-04")
class GitContextResolver(
    private val processRunner: ProcessRunner = JvmProcessRunner(),
) {
    fun resolve(workingDir: Path? = null): GitContext? {
        val dir = workingDir?.toAbsolutePath()?.normalize()?.toString()

        val insideRepo =
            try {
                processRunner.run(listOf("git", "rev-parse", "--is-inside-work-tree"), workingDir = dir)
            } catch (_: RuntimeJnksException) {
                return null
            }

        if (insideRepo.exitCode != 0 || insideRepo.stdout.trim() != "true") {
            return null
        }

        val (normalizedRemote, ambiguousRemotes) = resolveRemote(dir)
        val (localBranch, detachedHead) = resolveLocalBranch(dir)
        val (upstreamBranch, upstreamWarning) =
            if (localBranch != null) {
                resolveUpstream(dir, localBranch)
            } else {
                null to null
            }

        return GitContext(
            normalizedRemoteUrl = normalizedRemote,
            ambiguousRemotes = ambiguousRemotes,
            localBranch = localBranch,
            upstreamBranch = upstreamBranch,
            upstreamMismatchWarning = upstreamWarning,
            detachedHead = detachedHead,
        )
    }

    private fun resolveRemote(dir: String?): Pair<String?, List<String>> {
        val remotesResult = processRunner.run(listOf("git", "remote"), workingDir = dir)
        if (remotesResult.exitCode != 0) {
            return null to emptyList()
        }

        val remotes =
            remotesResult.stdout
                .lineSequence()
                .mapNotNull(String::trimmedOrNull)
                .toList()

        val selectedRemote =
            when {
                remotes.isEmpty() -> return null to emptyList()
                "origin" in remotes -> "origin"
                remotes.size == 1 -> remotes.single()
                else -> return null to remotes
            }

        val urlResult = processRunner.run(listOf("git", "remote", "get-url", selectedRemote), workingDir = dir)
        if (urlResult.exitCode != 0) {
            return null to emptyList()
        }
        val rawUrl = urlResult.stdout.trim()
        if (rawUrl.isEmpty()) {
            return null to emptyList()
        }
        return normalizeRemoteUrl(rawUrl) to emptyList()
    }

    private fun resolveLocalBranch(dir: String?): Pair<String?, Boolean> {
        val branchResult = processRunner.run(listOf("git", "branch", "--show-current"), workingDir = dir)
        if (branchResult.exitCode != 0) {
            return null to false
        }

        val current = branchResult.stdout.trim()
        if (current.isNotEmpty()) {
            return current to false
        }

        // Empty output from `git branch --show-current` can mean either detached HEAD or an unborn branch.
        val symbolicRef = processRunner.run(listOf("git", "symbolic-ref", "--short", "HEAD"), workingDir = dir)
        if (symbolicRef.exitCode == 0 && symbolicRef.stdout.isNotBlank()) {
            return symbolicRef.stdout.trim() to false
        }

        return null to true
    }

    private fun resolveUpstream(
        dir: String?,
        localBranch: String,
    ): Pair<String?, String?> {
        val upstreamResult =
            processRunner.run(
                listOf("git", "rev-parse", "--abbrev-ref", "--symbolic-full-name", "@{u}"),
                workingDir = dir,
            )
        if (upstreamResult.exitCode != 0) {
            return null to null
        }

        val fullUpstream = upstreamResult.stdout.trim()
        if (fullUpstream.isEmpty()) {
            return null to null
        }

        val configuredRemote =
            processRunner
                .run(listOf("git", "config", "--get", "branch.$localBranch.remote"), workingDir = dir)
                .takeIf { it.exitCode == 0 }
                ?.stdout
                .trimmedOrNull()

        val upstreamBranch =
            when {
                configuredRemote != null && fullUpstream.startsWith("$configuredRemote/") ->
                    fullUpstream.removePrefix("$configuredRemote/")
                fullUpstream.contains('/') ->
                    fullUpstream.substringAfter('/')
                else ->
                    fullUpstream
            }

        val warning =
            if (upstreamBranch != localBranch) {
                "Warning: local branch '$localBranch' tracks '$fullUpstream' (branch '$upstreamBranch'). " +
                    "Using local branch '$localBranch'; pass --upstream or -b <branch> to override."
            } else {
                null
            }

        return upstreamBranch to warning
    }

    companion object {
        // Require at least 2 chars for the SCP host so Windows drive letters (e.g. C:/repos/app) are not treated as SCP hosts.
        private val SCP_REMOTE_REGEX = Regex("""^(?:[^/@]+@)?([^/:]{2,}):(.+)$""")
        private val IPV6_SCP_REMOTE_REGEX = Regex("""^(?:[^/@]+@)?(\[[0-9A-Fa-f:.]+]):(.+)$""")

        /**
         * Normalizes any Git remote URL (HTTPS, HTTP, SSH, git://, SCP `git@host:org/repo`,
         * IPv6 SCP `[::1]:org/repo`) into `<lowercase-host>/<path>` with scheme, credentials,
         * port, trailing slashes, and `.git` stripped.
         */
        fun normalizeRemoteUrl(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            return when {
                trimmed.isEmpty() -> ""
                "://" in trimmed -> normalizeUriRemote(trimmed)
                else -> normalizeScpRemote(trimmed) ?: cleanRepoPath(trimmed)
            }
        }

        private fun normalizeUriRemote(trimmed: String): String =
            try {
                val uri = URI(trimmed)
                val host = extractHostFromUri(uri)?.lowercase()
                val cleanPath = cleanRepoPath(uri.path ?: "")
                combineHostAndPath(host, cleanPath)
            } catch (_: URISyntaxException) {
                cleanRepoPath(trimmed.substringAfter("://").substringAfter('@'))
            }

        private fun extractHostFromUri(uri: URI): String? {
            uri.host?.let { return it }
            // java.net.URI leaves `host` null for non-RFC hostnames containing underscores (e.g. `my_git.local`).
            val authority = uri.rawAuthority?.substringAfterLast('@') ?: return null
            if (authority.startsWith('[')) {
                val end = authority.indexOf(']')
                return if (end > 0) authority.substring(0, end + 1) else null
            }
            return authority.substringBefore(':').takeIf(String::isNotEmpty)
        }

        private fun normalizeScpRemote(trimmed: String): String? {
            val match = IPV6_SCP_REMOTE_REGEX.matchEntire(trimmed) ?: SCP_REMOTE_REGEX.matchEntire(trimmed) ?: return null
            val host = match.groupValues[1].lowercase()
            val path = cleanRepoPath(match.groupValues[2])
            return combineHostAndPath(host, path)
        }

        private fun combineHostAndPath(
            host: String?,
            cleanPath: String,
        ): String =
            when {
                host != null && cleanPath.isNotEmpty() -> "$host/$cleanPath"
                host != null -> host
                else -> cleanPath
            }

        private fun cleanRepoPath(path: String): String {
            var cleaned = path.trim().trim('/')
            if (cleaned.endsWith(".git", ignoreCase = true)) {
                cleaned = cleaned.dropLast(4).trimEnd('/')
            }
            return cleaned
        }
    }
}

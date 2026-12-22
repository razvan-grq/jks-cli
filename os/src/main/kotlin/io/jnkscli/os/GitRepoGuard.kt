package io.jnkscli.os

import io.jnkscli.core.model.AuthException
import io.jnkscli.core.model.RuntimeJnksException
import io.jnkscli.core.model.Spec
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isSymbolicLink

internal fun Path.existsOrSymlink(): Boolean = exists() || isSymbolicLink()

/**
 * Shared filesystem safety primitives for file-backed credential stores (`AUTH-01`, `AUTH-07`, `AUTH-08`):
 * - Refuses reading or writing credential files inside any git working tree (including via symlinked parents).
 * - Serializes read-modify-write mutations across both threads and OS processes via a sibling `.lock` file.
 */
@Spec("AUTH-01", "AUTH-07", "AUTH-08")
internal object GitRepoGuard {
    private val IN_PROCESS_LOCKS = ConcurrentHashMap<Path, Any>()

    fun <T> withFileLock(
        targetPath: Path,
        block: () -> T,
    ): T {
        val normalized = targetPath.toAbsolutePath().normalize()
        val parent =
            normalized.parent
                ?: throw RuntimeJnksException("Credentials path '$targetPath' has no parent directory")
        val lockPath = parent.resolve(".${normalized.fileName}.lock")
        val jvmMutex = IN_PROCESS_LOCKS.computeIfAbsent(lockPath) { Any() }
        return synchronized(jvmMutex) {
            try {
                parent.createDirectories()
                if (lockPath.isSymbolicLink()) {
                    throw AuthException("Refusing symbolic link at credentials lock path '$lockPath'")
                }
                FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
                    channel.lock().use {
                        block()
                    }
                }
            } catch (e: IOException) {
                throw RuntimeJnksException("Failed to acquire credentials lock for '$normalized': ${e.message}", e)
            }
        }
    }

    fun verifyOutsideGitRepo(
        targetPath: Path,
        homeDir: Path,
    ) {
        val normalizedPath = targetPath.toAbsolutePath().normalize()
        val normalizedHome = homeDir.toAbsolutePath().normalize()

        checkParentChainForGit(
            startDir = normalizedPath.parent,
            stopAtHome = normalizedHome,
            displayPath = normalizedPath,
        )

        val existingAncestor = findNearestExistingParent(normalizedPath.parent) ?: return
        val realAncestor = runCatching { existingAncestor.toRealPath() }.getOrNull() ?: return
        if (realAncestor == existingAncestor) return

        val realHome =
            if (normalizedHome.exists()) {
                runCatching { normalizedHome.toRealPath() }.getOrNull() ?: normalizedHome
            } else {
                normalizedHome
            }
        checkParentChainForGit(
            startDir = realAncestor,
            stopAtHome = realHome,
            displayPath = normalizedPath,
        )
    }

    private fun findNearestExistingParent(start: Path?): Path? {
        var dir = start
        while (dir != null && !dir.exists()) {
            dir = dir.parent
        }
        return dir
    }

    private fun checkParentChainForGit(
        startDir: Path?,
        stopAtHome: Path,
        displayPath: Path,
    ) {
        val underHome = startDir != null && startDir.startsWith(stopAtHome)
        var dir = startDir
        while (dir != null) {
            if (underHome && dir == stopAtHome) {
                // Stop before $HOME itself so bare/dotfile $HOME/.git setups are not falsely rejected.
                break
            }
            if (dir.parent == null) {
                break
            }
            if (dir.resolve(".git").exists()) {
                throw AuthException(
                    "Refusing to access credentials at '$displayPath': " +
                        "found '.git' in parent directory '$dir'. Store credentials outside git repositories.",
                )
            }
            dir = dir.parent
        }
    }
}

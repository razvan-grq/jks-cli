package io.jkscli.core.io

import io.jkscli.core.model.AuthException
import io.jkscli.core.model.Spec
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions

/**
 * Cross-platform owner-only permission and symlink checks for credential files (`AUTH-01`, `RELEASE-04`):
 * enforces `0600` on POSIX filesystems and owner-only NTFS ACLs on Windows.
 */
@Spec("AUTH-01", "RELEASE-04")
object PosixFileSecurity {
    private val GROUP_OR_OTHER_PERMS: Set<PosixFilePermission> =
        setOf(
            PosixFilePermission.GROUP_READ,
            PosixFilePermission.GROUP_WRITE,
            PosixFilePermission.GROUP_EXECUTE,
            PosixFilePermission.OTHERS_READ,
            PosixFilePermission.OTHERS_WRITE,
            PosixFilePermission.OTHERS_EXECUTE,
        )

    /**
     * Refuses symbolic links and enforces on POSIX filesystems that [path] has permissions no looser
     * than `0600` (no group or world read/write/execute bits). Throws [AuthException] (exit 11) otherwise.
     */
    fun requireOwnerOnlyPermissions(path: Path) {
        if (Files.isSymbolicLink(path)) {
            throw AuthException(
                "Refusing to read '$path': symbolic links are not allowed for credentials",
            )
        }

        val posixView =
            Files.getFileAttributeView(path, PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
        if (posixView == null) {
            WindowsAclSecurity.requireOwnerOnlyAcl(path)
            return
        }

        val perms =
            try {
                posixView.readAttributes().permissions()
            } catch (e: IOException) {
                throw AuthException("Unable to inspect permissions for '$path': ${e.message}", e)
            }

        val forbidden = perms.intersect(GROUP_OR_OTHER_PERMS)
        if (forbidden.isNotEmpty()) {
            val modeString = PosixFilePermissions.toString(perms)
            throw AuthException(
                "Refusing to read '$path': permissions ($modeString) are looser than 0600. Run: chmod 600 $path",
            )
        }
    }
}

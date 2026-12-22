package io.jnkscli.core.io

import io.jnkscli.core.model.AuthException
import io.jnkscli.core.model.Spec
import java.io.IOException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.fileAttributesViewOrNull
import kotlin.io.path.isSymbolicLink

/**
 * Cross-platform owner-only permission and symlink checks for credential files (`AUTH-01`, `RELEASE-04`):
 * enforces `0600` on POSIX filesystems and owner-only NTFS ACLs on Windows.
 */
@Spec("AUTH-01", "RELEASE-04")
object OwnerOnlyFileSecurity {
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
     * Refuses symbolic links and enforces that [path] is readable/writable only by its owner
     * (`0600` on POSIX, owner-only NTFS ACL on Windows). Throws [AuthException] (exit 11) otherwise.
     */
    fun requireOwnerOnlyPermissions(path: Path) {
        if (path.isSymbolicLink()) {
            throw AuthException(
                "Refusing to read '$path': symbolic links are not allowed for credentials",
            )
        }

        val posixView = path.fileAttributesViewOrNull<PosixFileAttributeView>(LinkOption.NOFOLLOW_LINKS)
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

        if (perms.any { it in GROUP_OR_OTHER_PERMS }) {
            val modeString = PosixFilePermissions.toString(perms)
            throw AuthException(
                "Refusing to read '$path': permissions ($modeString) are looser than 0600. Run: chmod 600 $path",
            )
        }
    }
}

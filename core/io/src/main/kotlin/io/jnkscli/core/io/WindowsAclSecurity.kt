package io.jnkscli.core.io

import io.jnkscli.core.model.AuthException
import io.jnkscli.core.model.Spec
import io.jnkscli.core.text.trimmedOrNull
import java.io.IOException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import kotlin.io.path.fileAttributesViewOrNull

/**
 * Typed Windows NTFS security principal supporting owner and built-in system identity checks.
 */
@JvmInline
internal value class WindowsPrincipal(val raw: String) {
    private val normalized: String
        get() = raw.trim().uppercase()

    private val accountName: String
        get() = raw.substringAfterLast('\\')

    val hasDomainPrefix: Boolean
        get() = '\\' in raw

    val isBuiltInAdministrators: Boolean
        get() = normalized in ADMINISTRATOR_PRINCIPALS

    fun matchesIdentity(
        other: WindowsPrincipal,
        defaultDomain: String? = null,
    ): Boolean {
        if (raw.equals(other.raw, ignoreCase = true)) return true
        // When one side is unqualified and defaultDomain is known (USERDOMAIN),
        // require the domain prefix to match so OTHERDOMAIN\alice never impersonates alice.
        if (other.accountName.isEmpty() || hasDomainPrefix == other.hasDomainPrefix) return false
        if (!accountName.equals(other.accountName, ignoreCase = true)) return false
        val expectedDomain = defaultDomain.trimmedOrNull() ?: return false
        val qualified = if (hasDomainPrefix) raw else other.raw
        val prefix = qualified.substringBeforeLast('\\')
        return prefix.equals(expectedDomain, ignoreCase = true)
    }

    fun isPermittedAlongside(
        owner: WindowsPrincipal,
        currentUser: WindowsPrincipal?,
        currentUserDomain: String?,
        allowedSystemPrincipals: Set<String>,
    ): Boolean {
        if (matchesIdentity(owner, currentUserDomain) || normalized in allowedSystemPrincipals) return true
        // Elevated Windows sessions assign new files to `BUILTIN\Administrators`; still allow the current OS user.
        return owner.isBuiltInAdministrators && currentUser != null && matchesIdentity(currentUser, currentUserDomain)
    }

    companion object {
        val ADMINISTRATOR_PRINCIPALS: Set<String> =
            setOf(
                """BUILTIN\ADMINISTRATORS""",
                "ADMINISTRATORS",
            )
    }
}

private data class WindowsAclSnapshot(
    val owner: WindowsPrincipal,
    val entries: List<AclEntry>,
)

/**
 * Windows NTFS owner-only ACL enforcement matching `AUTH-01` POSIX `0600` semantics (`RELEASE-04`).
 *
 * Uses pure JDK [AclFileAttributeView] with zero native/JNI dependencies:
 * - On write, restricts `credentials.yaml` exclusively to its owner (stripping inherited `Users` / `Everyone`).
 * - On load/update, refuses any `ALLOW` ACE granted to a principal other than the file owner,
 *   `NT AUTHORITY\SYSTEM`, or `BUILTIN\Administrators`.
 */
@Spec("AUTH-01", "RELEASE-04")
object WindowsAclSecurity {
    private const val FALLBACK_GRANT_PRINCIPAL = "<YOUR_WINDOWS_USER>"
    private val UNSAFE_GRANT_CHARS: Set<Char> = setOf('"', '\'', '$', '`', '%')

    private val OWNER_FILE_PERMISSIONS: Set<AclEntryPermission> =
        setOf(
            AclEntryPermission.READ_DATA,
            AclEntryPermission.WRITE_DATA,
            AclEntryPermission.APPEND_DATA,
            AclEntryPermission.READ_NAMED_ATTRS,
            AclEntryPermission.WRITE_NAMED_ATTRS,
            AclEntryPermission.READ_ATTRIBUTES,
            AclEntryPermission.WRITE_ATTRIBUTES,
            AclEntryPermission.DELETE,
            AclEntryPermission.READ_ACL,
            AclEntryPermission.WRITE_ACL,
            AclEntryPermission.SYNCHRONIZE,
        )

    private val ALLOWED_SYSTEM_PRINCIPALS: Set<String> =
        WindowsPrincipal.ADMINISTRATOR_PRINCIPALS +
            setOf(
                """NT AUTHORITY\SYSTEM""",
                "SYSTEM",
            )

    fun applyOwnerOnlyAclIfSupported(path: Path) {
        val aclView = path.aclViewOrNull() ?: return
        val ownerOnlyEntry =
            AclEntry.newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(aclView.owner)
                .setPermissions(OWNER_FILE_PERMISSIONS)
                .build()
        aclView.acl = listOf(ownerOnlyEntry)
    }

    fun requireOwnerOnlyAcl(path: Path) {
        val aclView = path.aclViewOrNull() ?: return
        val snapshot = readAclSnapshot(path, aclView)
        val currentUser = System.getProperty("user.name").trimmedOrNull()?.let(::WindowsPrincipal)
        // Prefer USERDOMAIN only (avoid falling back to COMPUTERNAME on domain-joined sessions with stripped env).
        val currentUserDomain = System.getenv("USERDOMAIN").trimmedOrNull()
        val disallowed = findDisallowedAllowPrincipals(snapshot.owner, snapshot.entries, currentUser, currentUserDomain)
        if (disallowed.isNotEmpty()) {
            val principals = disallowed.joinToString(", ", transform = WindowsPrincipal::raw)
            val remediation = buildRemediationHint(path, snapshot.owner, currentUser, currentUserDomain)
            throw AuthException(
                "Refusing to read '$path': Windows ACL grants access to non-owner principal(s) ($principals). $remediation",
            )
        }
    }

    internal fun buildRemediationHint(
        path: Path,
        owner: WindowsPrincipal,
        currentUser: WindowsPrincipal?,
        currentUserDomain: String?,
    ): String {
        val grantPrincipal = resolveGrantPrincipal(owner, currentUser, currentUserDomain)
        return """Run 'icacls "$path" /reset' and then 'icacls "$path" /inheritance:r /grant:r "$grantPrincipal:(R,W)"'."""
    }

    internal fun resolveGrantPrincipal(
        owner: WindowsPrincipal,
        currentUser: WindowsPrincipal?,
        currentUserDomain: String?,
    ): String {
        val domain = currentUserDomain.trimmedOrNull()
        val candidate =
            when {
                !owner.isBuiltInAdministrators -> owner.raw.trim()
                currentUser == null -> null
                !currentUser.hasDomainPrefix && domain != null -> "$domain\\${currentUser.raw.trim()}"
                else -> currentUser.raw.trim()
            }
        return candidate?.takeIf(::isSafeGrantPrincipal) ?: FALLBACK_GRANT_PRINCIPAL
    }

    private fun isSafeGrantPrincipal(principal: String): Boolean =
        principal.isNotBlank() &&
            principal.none { ch -> ch in UNSAFE_GRANT_CHARS || ch.code < 0x20 || ch.code == 0x7F }

    internal fun findDisallowedAllowPrincipals(
        ownerName: String,
        entries: List<AclEntry>,
        currentUserName: String? = System.getProperty("user.name"),
        currentUserDomain: String? = System.getenv("USERDOMAIN").trimmedOrNull(),
    ): List<String> =
        findDisallowedAllowPrincipals(
            owner = WindowsPrincipal(ownerName),
            entries = entries,
            currentUser = currentUserName.trimmedOrNull()?.let(::WindowsPrincipal),
            currentUserDomain = currentUserDomain,
        ).map(WindowsPrincipal::raw)

    private fun findDisallowedAllowPrincipals(
        owner: WindowsPrincipal,
        entries: List<AclEntry>,
        currentUser: WindowsPrincipal?,
        currentUserDomain: String?,
    ): List<WindowsPrincipal> =
        entries
            .asSequence()
            .mapNotNull { it.allowedPrincipalOrNull() }
            .filterNot { it.isPermittedAlongside(owner, currentUser, currentUserDomain, ALLOWED_SYSTEM_PRINCIPALS) }
            .distinctBy(WindowsPrincipal::raw)
            .toList()

    private fun Path.aclViewOrNull(): AclFileAttributeView? =
        fileAttributesViewOrNull<AclFileAttributeView>(LinkOption.NOFOLLOW_LINKS)

    private fun readAclSnapshot(
        path: Path,
        aclView: AclFileAttributeView,
    ): WindowsAclSnapshot =
        try {
            WindowsAclSnapshot(
                owner = WindowsPrincipal(aclView.owner.name),
                entries = aclView.acl.toList(),
            )
        } catch (e: IOException) {
            throw AuthException("Unable to inspect Windows ACLs for '$path': ${e.message}", e)
        }

    private fun AclEntry.allowedPrincipalOrNull(): WindowsPrincipal? =
        takeIf { type() == AclEntryType.ALLOW && permissions().isNotEmpty() }
            ?.let { WindowsPrincipal(principal().name) }
}

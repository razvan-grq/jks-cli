package io.jkscli.core.io

import io.jkscli.core.model.AuthException
import io.jkscli.core.model.Spec
import java.nio.file.Files
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.UserPrincipal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Spec("AUTH-01", "RELEASE-04")
class WindowsAclSecurityTest {
    private fun fakePrincipal(name: String): UserPrincipal = UserPrincipal { name }

    private fun allowEntry(
        principal: String,
        vararg perms: AclEntryPermission = arrayOf(AclEntryPermission.READ_DATA),
    ): AclEntry =
        AclEntry.newBuilder()
            .setType(AclEntryType.ALLOW)
            .setPrincipal(fakePrincipal(principal))
            .setPermissions(perms.toSet())
            .build()

    private fun denyEntry(principal: String): AclEntry =
        AclEntry.newBuilder()
            .setType(AclEntryType.DENY)
            .setPrincipal(fakePrincipal(principal))
            .setPermissions(AclEntryPermission.READ_DATA)
            .build()

    @Test
    fun `permits owner, SYSTEM, and Administrators while rejecting Everyone, Users, and other users`() {
        val safeEntries =
            listOf(
                allowEntry("CORP\\jdoe", AclEntryPermission.READ_DATA, AclEntryPermission.WRITE_DATA),
                allowEntry("NT AUTHORITY\\SYSTEM", AclEntryPermission.READ_DATA),
                allowEntry("BUILTIN\\Administrators", AclEntryPermission.READ_DATA),
                denyEntry("Everyone"),
            )
        assertTrue(WindowsAclSecurity.findDisallowedAllowPrincipals("CORP\\jdoe", safeEntries).isEmpty())

        val unsafeEntries =
            safeEntries +
                listOf(
                    allowEntry("Everyone", AclEntryPermission.READ_DATA),
                    allowEntry("BUILTIN\\Users", AclEntryPermission.READ_DATA),
                    allowEntry("NT AUTHORITY\\Authenticated Users", AclEntryPermission.READ_DATA),
                    allowEntry("CORP\\otheruser", AclEntryPermission.READ_DATA),
                )
        assertEquals(
            listOf("Everyone", "BUILTIN\\Users", "NT AUTHORITY\\Authenticated Users", "CORP\\otheruser"),
            WindowsAclSecurity.findDisallowedAllowPrincipals("CORP\\jdoe", unsafeEntries),
        )
    }

    @Test
    fun `permits current Windows user when elevated admin ownership defaults to BUILTIN Administrators`() {
        val entries =
            listOf(
                allowEntry("""RUNNER-VM\runneradmin""", AclEntryPermission.READ_DATA, AclEntryPermission.WRITE_DATA),
                allowEntry("""OTHERDOMAIN\runneradmin""", AclEntryPermission.READ_DATA),
                allowEntry("""\Everyone""", AclEntryPermission.READ_DATA),
                allowEntry("""RUNNER-VM\otheruser""", AclEntryPermission.READ_DATA),
            )
        assertEquals(
            listOf("""OTHERDOMAIN\runneradmin""", """\Everyone""", """RUNNER-VM\otheruser"""),
            WindowsAclSecurity.findDisallowedAllowPrincipals(
                ownerName = """BUILTIN\Administrators""",
                entries = entries,
                currentUserName = "runneradmin",
                currentUserDomain = "RUNNER-VM",
            ),
        )
    }

    @Test
    fun `handles case-insensitive owner matching and live NTFS enforcement when running on Windows`() {
        val entries = listOf(allowEntry("corp\\JDOE"))
        assertTrue(WindowsAclSecurity.findDisallowedAllowPrincipals("CORP\\jdoe", entries).isEmpty())

        if (!SafePathResolver.isWindowsHost()) return

        val tempDir = Files.createTempDirectory("jks-win-acl-test")
        try {
            val creds = tempDir.resolve("credentials.yaml")
            AtomicFileWriter.writeUtf8(creds, "profiles: {}\n", ownerOnly = true)
            OwnerOnlyFileSecurity.requireOwnerOnlyPermissions(creds)

            val aclView = Files.getFileAttributeView(creds, AclFileAttributeView::class.java)
            val everyone = creds.fileSystem.userPrincipalLookupService.lookupPrincipalByName("Everyone")
            val loosened =
                aclView.acl +
                    AclEntry.newBuilder()
                        .setType(AclEntryType.ALLOW)
                        .setPrincipal(everyone)
                        .setPermissions(AclEntryPermission.READ_DATA)
                        .build()
            aclView.acl = loosened
            assertFailsWith<AuthException> { OwnerOnlyFileSecurity.requireOwnerOnlyPermissions(creds) }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }
}

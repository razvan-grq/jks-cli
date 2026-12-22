package io.jnkscli.core.io

import io.jnkscli.core.model.AuthException
import io.jnkscli.core.model.Spec
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.UserPrincipal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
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

        val tempDir = Files.createTempDirectory("jnks-win-acl-test")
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
            val ex = assertFailsWith<AuthException> { OwnerOnlyFileSecurity.requireOwnerOnlyPermissions(creds) }
            assertTrue("icacls" in ex.message, ex.message)
            assertFalse("&&" in ex.message, ex.message)
            assertFalse("%USERNAME%" in ex.message, ex.message)
            assertFalse('\n' in ex.message, ex.message)

            // Running the emitted two-step icacls remediation commands must restore an owner-only ACL accepted by requireOwnerOnlyPermissions.
            val hintRegex =
                Regex("""Run 'icacls "([^"]+)" /reset' and then 'icacls "([^"]+)" /inheritance:r /grant:r "([^"]+):\(R,W\)"'\.""")
            val match = hintRegex.find(ex.message)
            assertTrue(match != null, "Expected portable icacls remediation hint, got: ${ex.message}")
            val (resetTarget, grantTarget, grantPrincipal) = match.destructured
            assertEquals(creds.toString(), resetTarget)
            assertEquals(creds.toString(), grantTarget)

            val resetProc = ProcessBuilder("icacls", resetTarget, "/reset").redirectErrorStream(true).start()
            val resetOut = resetProc.inputStream.bufferedReader().readText()
            assertEquals(0, resetProc.waitFor(), "icacls /reset failed: $resetOut")

            val grantProc =
                ProcessBuilder("icacls", grantTarget, "/inheritance:r", "/grant:r", "$grantPrincipal:(R,W)")
                    .redirectErrorStream(true)
                    .start()
            val grantOut = grantProc.inputStream.bufferedReader().readText()
            assertEquals(0, grantProc.waitFor(), "icacls /inheritance:r /grant:r failed: $grantOut")
            OwnerOnlyFileSecurity.requireOwnerOnlyPermissions(creds)
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `buildRemediationHint emits portable single-line icacls guidance for normal, elevated, and unsafe principals`() {
        val credsPath = Path.of("""C:\Users\jdoe\.config\jnks\credentials.yaml""")

        val normalHint =
            WindowsAclSecurity.buildRemediationHint(
                path = credsPath,
                owner = WindowsPrincipal("""CORP\jdoe"""),
                currentUser = WindowsPrincipal("jdoe"),
                currentUserDomain = "CORP",
            )
        assertEquals(
            """Run 'icacls "$credsPath" /reset' and then 'icacls "$credsPath" /inheritance:r /grant:r "CORP\jdoe:(R,W)"'.""",
            normalHint,
        )
        assertFalse("&&" in normalHint)
        assertFalse("%USERNAME%" in normalHint)
        assertFalse('\n' in normalHint)

        val elevatedDomainHint =
            WindowsAclSecurity.buildRemediationHint(
                path = credsPath,
                owner = WindowsPrincipal("""BUILTIN\Administrators"""),
                currentUser = WindowsPrincipal("runneradmin"),
                currentUserDomain = "RUNNER-VM",
            )
        assertEquals(
            """Run 'icacls "$credsPath" /reset' and then 'icacls "$credsPath" /inheritance:r /grant:r "RUNNER-VM\runneradmin:(R,W)"'.""",
            elevatedDomainHint,
        )

        val elevatedQualifiedUserHint =
            WindowsAclSecurity.buildRemediationHint(
                path = credsPath,
                owner = WindowsPrincipal("""BUILTIN\Administrators"""),
                currentUser = WindowsPrincipal("""CORP\alice"""),
                currentUserDomain = "OTHER",
            )
        assertTrue(""""CORP\alice:(R,W)"""" in elevatedQualifiedUserHint, elevatedQualifiedUserHint)

        val elevatedNoDomainHint =
            WindowsAclSecurity.buildRemediationHint(
                path = credsPath,
                owner = WindowsPrincipal("Administrators"),
                currentUser = WindowsPrincipal("localuser"),
                currentUserDomain = "   ",
            )
        assertTrue(""""localuser:(R,W)"""" in elevatedNoDomainHint, elevatedNoDomainHint)

        val paddedOwnerHint =
            WindowsAclSecurity.buildRemediationHint(
                path = credsPath,
                owner = WindowsPrincipal("""  CORP\jdoe  """),
                currentUser = null,
                currentUserDomain = null,
            )
        assertTrue(""""CORP\jdoe:(R,W)"""" in paddedOwnerHint, paddedOwnerHint)

        val paddedElevatedHint =
            WindowsAclSecurity.buildRemediationHint(
                path = credsPath,
                owner = WindowsPrincipal("""  BUILTIN\Administrators  """),
                currentUser = WindowsPrincipal("  runneradmin  "),
                currentUserDomain = "  RUNNER-VM  ",
            )
        assertTrue(""""RUNNER-VM\runneradmin:(R,W)"""" in paddedElevatedHint, paddedElevatedHint)

        val elevatedMissingUserHint =
            WindowsAclSecurity.buildRemediationHint(
                path = credsPath,
                owner = WindowsPrincipal("""BUILTIN\Administrators"""),
                currentUser = null,
                currentUserDomain = "CORP",
            )
        assertTrue(""""<YOUR_WINDOWS_USER>:(R,W)"""" in elevatedMissingUserHint, elevatedMissingUserHint)

        val unsafePrincipals =
            listOf(
                """CORP\a"b""",
                """CORP\a'b""",
                """CORP\${'$'}user""",
                """CORP\a`b""",
                """CORP\%USERNAME%""",
                "CORP\\line\nbreak",
                "CORP\\del\u007Fchar",
                "   ",
            )
        for (unsafe in unsafePrincipals) {
            val hint =
                WindowsAclSecurity.buildRemediationHint(
                    path = credsPath,
                    owner = WindowsPrincipal(unsafe),
                    currentUser = null,
                    currentUserDomain = null,
                )
            assertTrue(""""<YOUR_WINDOWS_USER>:(R,W)"""" in hint, "Expected fallback for '$unsafe': $hint")
            assertFalse("&&" in hint)
            assertFalse("%USERNAME%" in hint)
            assertFalse('\n' in hint)
        }
    }
}

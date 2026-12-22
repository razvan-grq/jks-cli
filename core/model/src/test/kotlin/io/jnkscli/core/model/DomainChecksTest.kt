package io.jnkscli.core.model

import io.jnkscli.core.text.displayMessage
import io.jnkscli.core.text.matchesGlob
import io.jnkscli.core.text.nullIfBlank
import io.jnkscli.core.text.trimmedOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DomainChecksTest {
    @Test
    fun `text extensions handle null blank and whitespace cleanly`() {
        assertNull((null as String?).nullIfBlank())
        assertNull("   ".nullIfBlank())
        assertEquals("  abc  ", "  abc  ".nullIfBlank())

        assertNull((null as String?).trimmedOrNull())
        assertNull("  \t ".trimmedOrNull())
        assertEquals("abc", "  abc \n".trimmedOrNull())

        assertEquals("boom", IllegalStateException("boom").displayMessage("fallback"))
        assertEquals("IllegalStateException", IllegalStateException("   ").displayMessage("fallback"))
    }

    @Test
    fun `domain checks enforce contracts and throw typed exceptions`() {
        val value: String? = "ok"
        val nonNull = requireNotNullUsage(value) { "missing" }
        assertEquals("ok", nonNull)

        requireUsage(true) { "never" }
        assertFailsWith<UsageException> { requireUsage(false) { "bad usage" } }
        assertFailsWith<UsageException> { requireNotNullUsage(null as String?) { "missing value" } }

        requireSafety(true) { "never" }
        assertFailsWith<SafetyException> { requireSafety(false) { "unsafe" } }
    }

    @Test
    fun `jenkins job path supports slash joining, case-insensitive matching, and url encoding`() {
        val root = JenkinsJobPath.of(" /Platform // CI-Service-A/ ")
        assertEquals("Platform/CI-Service-A", root.value)
        assertEquals(JenkinsJobPath.of("Platform"), root.parent)
        assertEquals("CI-Service-A", root.leafName)

        val child = root / "feature/my-branch"
        assertEquals("Platform/CI-Service-A/feature/my-branch", child.value)
        assertTrue(root matches "platform/ci-service-a")
        assertFalse(root matches "platform/other")

        assertEquals("job/Platform/job/CI-Service-A/job/feature%252Fmy-branch", root.toApiUrlPath("feature/my-branch"))
        assertEquals("job/Platform/job/CI-Service-A/42", root.toBuildUrlPath(42))
        assertTrue("github.com/org/service-a" matchesGlob "github.com/org/*")
        assertFalse("github.com/other/service-a" matchesGlob "github.com/org/*")
    }
}

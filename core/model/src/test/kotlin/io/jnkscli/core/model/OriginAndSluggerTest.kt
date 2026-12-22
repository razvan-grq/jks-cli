package io.jnkscli.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class OriginAndSluggerTest {
    @Test
    @Spec("AUTH-01")
    fun `origin normalizes scheme host and default ports`() {
        val o1 = Origin.parse("HTTPS://Jenkins.Example.COM:443/jenkins/")
        assertEquals("https://jenkins.example.com", o1.canonical())
        assertTrue(o1.isHttps)

        val o2 = Origin.parse("https://jenkins.example.com")
        assertEquals(o1, o2)

        val o3 = Origin.parse("http://127.0.0.1:18080/jenkins")
        assertEquals("http://127.0.0.1:18080", o3.canonical())
        assertFalse(o3.isHttps)

        assertEquals("http://127.0.0.1:18080/jenkins", Origin.normalizeBaseUrl("http://127.0.0.1:18080/jenkins/"))
        assertEquals("https://jenkins.example.com", Origin.normalizeBaseUrl("https://jenkins.example.com/"))
    }

    @Test
    fun `origin rejects embedded credentials invalid schemes and queries`() {
        assertFailsWith<UsageException> { Origin.parse("https://user:pass@jenkins.example.com") }
        assertFailsWith<UsageException> { Origin.parse("ftp://jenkins.example.com") }
        assertFailsWith<UsageException> { Origin.parse("jenkins.example.com") }
        assertFailsWith<UsageException> { Origin.normalizeBaseUrl("https://jenkins.example.com/?foo=bar") }
    }

    @Test
    @Spec("NAMING-03", "IO-03")
    fun `slugger keeps safe names untouched and hashes modified names collision-free`() {
        assertEquals("service-a", Slugger.slug("service-a"))
        assertEquals("MR-42", Slugger.slug("MR-42"))

        val slashSlug = Slugger.slug("feature/x")
        val underscoreSlug = Slugger.slug("feature_x")
        val dashSlug = Slugger.slug("feature-x")
        val colonSlug = Slugger.slug("feature:x")

        assertTrue(slashSlug.startsWith("feature_x-"))
        assertEquals(16, slashSlug.length) // "feature_x" (9) + "-" (1) + 6 hex
        assertEquals("feature_x", underscoreSlug)
        assertEquals("feature-x", dashSlug)
        assertNotEquals(slashSlug, underscoreSlug)
        assertNotEquals(slashSlug, colonSlug)

        // Windows reserved names (including COM0/LPT0 per CR-31) and dot edge cases
        val conSlug = Slugger.slug("CON")
        assertTrue(conSlug.startsWith("_CON-"))
        assertTrue(Slugger.slug("COM0").startsWith("_COM0-"))
        assertTrue(Slugger.slug("LPT0").startsWith("_LPT0-"))
        val dotSlug = Slugger.slug("..")
        assertTrue(dotSlug.startsWith("_-"))
        val trailingDot = Slugger.slug("foo.")
        assertTrue(trailingDot.startsWith("foo_-"))

        // CR-12: collision-free runDirectoryName across tuple boundaries, case-only differences, and long names
        val dirWithChild = Slugger.runDirectoryName("service-a", "feature/x", 14)
        assertTrue(dirWithChild.startsWith("service-a-"))
        assertTrue(dirWithChild.contains("-14-"))
        assertEquals(dirWithChild, Slugger.runDirectoryName("service-a", "feature/x", 14))

        val dirStandalone = Slugger.runDirectoryName("service-a-e2e", null, 3899)
        assertTrue(dirStandalone.startsWith("service-a-e2e-3899-"))

        assertNotEquals(
            Slugger.runDirectoryName("a-b", "c", 1),
            Slugger.runDirectoryName("a", "b-c", 1),
        )
        assertNotEquals(
            Slugger.runDirectoryName("Foo", null, 1),
            Slugger.runDirectoryName("foo", null, 1),
        )
        val longDir = Slugger.runDirectoryName("job-" + "x".repeat(300), "branch-" + "y".repeat(300), 42)
        assertTrue(longDir.length <= 200, "Expected bounded directory name length, got ${longDir.length}")
    }

    @Test
    @Spec("AUTH-01")
    fun `credential toString redacts token`() {
        val cred = Credential(Origin.parse("https://jenkins.example.com"), "11a2b3c4secret")
        assertFalse(cred.toString().contains("11a2b3c4secret"))
        assertTrue(cred.toString().contains("<redacted>"))
    }
}

package io.jkscli.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class OriginAndSluggerTest {
    @Test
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

        // Windows reserved names and dot edge cases
        val conSlug = Slugger.slug("CON")
        assertTrue(conSlug.startsWith("_CON-"))
        val dotSlug = Slugger.slug("..")
        assertTrue(dotSlug.startsWith("_-"))
        val trailingDot = Slugger.slug("foo.")
        assertTrue(trailingDot.startsWith("foo_-"))

        assertEquals(
            "service-a-$slashSlug-14",
            Slugger.runDirectoryName("service-a", "feature/x", 14),
        )
        assertEquals(
            "service-a-e2e-3899",
            Slugger.runDirectoryName("service-a-e2e", null, 3899),
        )
    }

    @Test
    fun `credential toString redacts token`() {
        val cred = Credential(Origin.parse("https://jenkins.example.com"), "11a2b3c4secret")
        assertFalse(cred.toString().contains("11a2b3c4secret"))
        assertTrue(cred.toString().contains("<redacted>"))
    }
}

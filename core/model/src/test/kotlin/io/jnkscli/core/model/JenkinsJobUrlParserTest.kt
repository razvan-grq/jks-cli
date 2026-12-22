package io.jnkscli.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class JenkinsJobUrlParserTest {
    @Test
    @Spec("CONFIG-07", "NAMING-02")
    fun `parses matching job URLs, context prefixes, encoded segments, and logical paths`() {
        assertEquals(
            "Platform/CI-Service-A",
            JenkinsJobUrlParser.parseForProfile(
                "https://jenkins.example.com/job/Platform/job/CI-Service-A/",
                "https://jenkins.example.com",
            ).value,
        )
        assertEquals(
            "Platform/Service A+B",
            JenkinsJobUrlParser.parseForProfile(
                "https://jenkins.example.com/ci/job/Platform/job/Service%20A+B",
                "https://jenkins.example.com/ci",
            ).value,
        )
        assertEquals(
            "Platform/CI-Service-A",
            JenkinsJobUrlParser.parseForProfile("Platform/CI-Service-A", "https://jenkins.example.com").value,
        )
        assertEquals(
            "Platform/CI-Service-A",
            JenkinsJobUrlParser.parseForProfile("/job/Platform/job/CI-Service-A/", "https://jenkins.example.com").value,
        )
    }

    @Test
    @Spec("CONFIG-07")
    fun `rejects origin mismatch, prefix mismatch, embedded credentials, and build URLs`() {
        // Different host / scheme / port
        assertFailsWith<UsageException> {
            JenkinsJobUrlParser.parseForProfile(
                "https://other.example.com/job/Platform/job/A",
                "https://jenkins.example.com",
            )
        }
        assertFailsWith<UsageException> {
            JenkinsJobUrlParser.parseForProfile(
                "http://jenkins.example.com/job/Platform/job/A",
                "https://jenkins.example.com",
            )
        }
        // Prefix boundary mismatch (/ci-other must not match /ci)
        assertFailsWith<UsageException> {
            JenkinsJobUrlParser.parseForProfile(
                "https://jenkins.example.com/ci-other/job/Platform/job/A",
                "https://jenkins.example.com/ci",
            )
        }
        // Embedded credentials
        assertFailsWith<UsageException> {
            JenkinsJobUrlParser.parseForProfile(
                "https://user:pass@jenkins.example.com/job/Platform/job/A",
                "https://jenkins.example.com",
            )
        }
        // Build number URL instead of job URL
        assertFailsWith<UsageException> {
            JenkinsJobUrlParser.parseForProfile(
                "https://jenkins.example.com/job/Platform/job/A/42/",
                "https://jenkins.example.com",
            )
        }
        assertFailsWith<UsageException> {
            JenkinsJobUrlParser.parseForProfile("   ", "https://jenkins.example.com")
        }
        // Encoded slash, malformed percent-escape, blank decoded segment, scheme-relative, schemeless creds
        assertFailsWith<UsageException> {
            JenkinsJobUrlParser.parseForProfile(
                "https://jenkins.example.com/job/Platform/job/feature%2Ffoo/",
                "https://jenkins.example.com",
            )
        }
        assertFailsWith<UsageException> {
            JenkinsJobUrlParser.parseForProfile(
                "https://jenkins.example.com/job/Platform/job/a%2F..%2Fb",
                "https://jenkins.example.com",
            )
        }
        assertFailsWith<UsageException> {
            JenkinsJobUrlParser.parseForProfile(
                "https://jenkins.example.com/job/Platform/job/Service%20A%ZZ",
                "https://jenkins.example.com",
            )
        }
        assertFailsWith<UsageException> {
            JenkinsJobUrlParser.parseForProfile(
                "https://jenkins.example.com/job/%20",
                "https://jenkins.example.com",
            )
        }
        assertFailsWith<UsageException> {
            JenkinsJobUrlParser.parseForProfile(
                "//other.example.com/job/Platform/job/A",
                "https://jenkins.example.com",
            )
        }
        assertFailsWith<UsageException> {
            JenkinsJobUrlParser.parseForProfile(
                "user:secret@jenkins.example.com/job/Platform/job/A",
                "https://jenkins.example.com",
            )
        }
        // Relative context-prefixed path strips basePath cleanly
        assertEquals(
            "Platform/A",
            JenkinsJobUrlParser.parseForProfile(
                "/ci/job/Platform/job/A",
                "https://jenkins.example.com/ci",
            ).value,
        )
        // Redacts userInfo and query strings from diagnostic error messages
        val err =
            assertFailsWith<UsageException> {
                JenkinsJobUrlParser.parseForProfile(
                    "https://user:topsecret@jenkins.example.com/job/A[1]?token=abc",
                    "https://jenkins.example.com",
                )
            }
        assertEquals(false, err.message.contains("topsecret"))
        assertEquals(false, err.message.contains("abc"))
    }

    @Test
    @Spec("CONFIG-07")
    fun `suggests valid short aliases from job leaf names`() {
        assertEquals("ci-service-a", JenkinsJobUrlParser.suggestAlias(JenkinsJobPath.of("Platform/CI-Service-A")))
        assertEquals("my-app", JenkinsJobUrlParser.suggestAlias(JenkinsJobPath.of("Team/my app!")))
        assertEquals("service", JenkinsJobUrlParser.suggestAlias(JenkinsJobPath.of("Team/!!!")))
    }
}

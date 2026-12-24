package io.jnkscli.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Spec("NAMING-04")
class JenkinsLinkTest {
    private val base = "http://127.0.0.1:18080/jenkins"
    private val multibranch = "$base/job/Platform/job/Service-A-MB"

    private fun parse(
        link: String,
        baseUrl: String = base,
    ) = JenkinsLink.parseOrNull(link, baseUrl)

    private fun number(value: Int) = LinkedBuild.Number(RunRef.BuildNumber(value))

    /** The left side is copied from Jenkins 2.580.3 (`spike/jenkins`), as its pages and API give it. */
    @Test
    fun `reads the branches of the live fixture`() {
        val branches =
            mapOf(
                "a=b,c" to "a=b,c",
                "feature%252Fadd(x)" to "feature%2Fadd(x)",
                "feature%252Fx" to "feature%2Fx",
                "feature%252F%C3%BCbung" to "feature%2Fübung",
                "feature%252Fübung" to "feature%2Fübung",
                "fix%252312" to "fix%2312",
                "main" to "main",
                "rel%252F1.0+b" to "rel%2F1.0+b",
                "team%252F@scope%252Fpkg" to "team%2F@scope%2Fpkg",
            )
        for ((segment, name) in branches) {
            val link = parse("$multibranch/job/$segment/1/")
            assertEquals(JenkinsLink(JenkinsJobPath.of("Platform/Service-A-MB/$name"), number(1)), link, segment)
        }
    }

    @Test
    fun `finds the job and build in every kind of page address`() {
        val job = JenkinsJobPath.of("Platform/Service-A-MB/main")
        val main = "$multibranch/job/main"
        for (page in listOf("", "/", "/console", "/consoleFull", "/artifact/a%20b.txt/*view*/", "/artifact/a[1]|100%.txt", "/artifact/me@home.txt", "/pipeline-overview/?selected-node=[7]", "/console#L10")) {
            assertEquals(JenkinsLink(job, number(12)), parse("$main/12$page"), page)
        }
        for (page in listOf("", "/", "/changes", "/configure", "/workflow-stage", "/12a/")) {
            assertEquals(JenkinsLink(job, build = null), parse("$main$page"), page)
        }
        for (name in listOf("lastBuild", "lastCompletedBuild", "lastStableBuild", "lastSuccessfulBuild", "lastFailedBuild")) {
            assertEquals(LinkedBuild.Moving(name), parse("$main/$name/console")?.build)
        }
        val viaViews = "$base/view/all/job/Platform/view/All/job/Service-A-MB/view/default/job/main/12/"
        assertEquals(JenkinsLink(job, number(12)), parse(viaViews))
        assertEquals(JenkinsLink(job, number(12)), parse("$base/user/jdoe/my-views/view/all/job/Platform/job/Service-A-MB/job/main/12/"))
        for (own in listOf("me", "user/jdoe@example.com")) {
            assertEquals(JenkinsLink(job, number(12)), parse("$base/$own/my-views/view/a@b/job/Platform/job/Service-A-MB/job/main/12/"), own)
        }
        assertEquals(JenkinsJobPath.of("job/view"), parse("$base/job/job/job/view/")?.jobPath, "jobs may be called 'job' or 'view'")
        assertEquals(JenkinsLink(job, number(12)), parse("  HTTP://127.0.0.1:18080/jenkins/job/Platform/job/Service-A-MB/job/main/12\n"))
    }

    @Test
    fun `belongs only to the Jenkins with the same scheme, host, port and context path`() {
        val link = "https://jenkins.example.com/ci/job/A/14/"
        assertEquals("A", parse(link, "https://jenkins.example.com/ci")?.jobPath?.value)
        assertEquals("A", parse("https://JENKINS.example.com:443/ci/job/A/14/", "https://jenkins.example.com/ci")?.jobPath?.value)
        for (other in listOf(
            "http://jenkins.example.com/ci",
            "https://jenkins.example.com:8443/ci",
            "https://jenkins.example.com.evil.test/ci",
            "https://jenkins.example.com/c",
            "https://jenkins.example.com/ci/more",
            "https://jenkins.example.com",
        )) {
            assertNull(parse(link, other), other)
        }
        assertNull(parse("https://jenkins.example.com/cix/job/A/14/", "https://jenkins.example.com/ci"))
        for (page in listOf("$base/", "$base/computer/", "$base/queue/item/7/", "$base/view/all/builds", "$base/job")) {
            assertNull(parse(page), page)
        }
    }

    @Test
    fun `refuses names no Jenkins link contains and never repeats a password`() {
        for (segment in listOf("feature%2Fx", "a%2F..%2Fb", "%2E%2E", "%20", "bad%ZZ", "a%0Ab", "a%5Cb")) {
            assertFailsWith<UsageException>(segment) { parse("$base/job/$segment/14/") }
        }
        assertFailsWith<UsageException> { parse("$base/job/A/0/") }
        assertFailsWith<UsageException> { parse("$base/job/A/99999999999/") }
        for (link in listOf("https://u:s3cret@h/job/A/1/", "https://u:s3#cret@h/job/A/1/", "https://u:s3?cret@h/job/A/1/", "https://u:s3[cret@h/", "https://u:s3/cret@h/job/A/1/", "https://u:1/s3@h/job/A/1/")) {
            val message = assertFailsWith<UsageException>(link) { parse(link) }.message
            assertTrue("credentials" in message && "s3" !in message, message)
        }
    }

    @Test
    fun `never repeats an address it cannot read`() {
        for (link in listOf("https:///job/A/1/", "https://u:s3/job/A/1/", "https://[s3/job/A/1/", "https://h:99999/job/A/1/")) {
            val message = assertFailsWith<UsageException>(link) { parse(link) }.message
            assertEquals("The link does not start with a valid Jenkins address.", message, link)
        }
    }

    @Test
    fun `is told apart from every run ID and target`() {
        for (link in listOf("https://h/job/A/1/", "http://h", " HTTPS://h/")) assertTrue(JenkinsLink.isLink(link), link)
        for (name in listOf("service-a:feature/x#14", "work@service-a#q7", "https", "https:x", "ftp://h/", ":http://x", "a:b://c")) {
            assertFalse(JenkinsLink.isLink(name), name)
        }
    }
}

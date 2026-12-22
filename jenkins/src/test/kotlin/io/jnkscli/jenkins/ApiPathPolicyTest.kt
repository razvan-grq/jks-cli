package io.jnkscli.jenkins

import io.jnkscli.core.model.JenkinsPathEncoder
import io.jnkscli.core.model.RuntimeJnksException
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.UsageException
import io.jnkscli.jenkins.fixtures.givenJenkins
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ApiPathPolicyTest {
    private val configuredJobs = listOf("Platform/CI-Service-A", "Platform/Test/Service-A-E2E")
    private val multibranchJobs = listOf("Platform/Service-A-MB")

    /**
     * Every branch seeded into the spike multibranch job (`spike/jenkins/Dockerfile`) mapped to the exact
     * `/job/<segment>` that jnks produces: `NameEncoder.encode` (`%2F` for `/`, `%23` for `#`), then HTTP
     * path encoding (`%25` for `%`), so a `/` in a branch name only appears after the second decode.
     */
    private val spikeSeedChildSegments =
        linkedMapOf(
            "main" to "main",
            "feature/x" to "feature%252Fx",
            "fix#12" to "fix%252312",
            "rel/1.0+b" to "rel%252F1.0%2Bb",
            "feature/add(x)" to "feature%252Fadd%28x%29",
            "team/@scope/pkg" to "team%252F%40scope%252Fpkg",
            "a=b,c" to "a%3Db%2Cc",
            "feature/übung" to "feature%252F%C3%BCbung",
        )

    private val encodedSeparatorAndTraversalPaths =
        listOf(
            "/job/Platform/job/Service-A-MB/1/artifact/..%2F..%2Fbuild",
            "/job/Platform/job/Service-A-MB/job/a%2Fb/1/api/json",
            "/job/Platform/job/Service-A-MB/job/feature%2fx/1/api/json",
            "/job/Platform/job/Service-A-MB/job/%252E%252E/1/api/json",
            "/job/Platform/job/Service-A-MB/job/%252e/1/api/json",
            "/job/Platform/job/Service-A-MB/job/x%252F..%252Fbuild/1/api/json",
            "/job/Platform/job/Service-A-MB/job/x%252f%252E%252E%252fbuild/1/api/json",
            "/job/Platform/job/Service-A-MB/job/x%252F.%252Fy/1/api/json",
            "/job/Platform/job/Service-A-MB/job/%252Fx/1/api/json",
            "/job/Platform/job/Service-A-MB/job/x%252F/1/api/json",
            "/job/Platform/job/Service-A-MB/job/x%252F%252Fy/1/api/json",
            "/job/Platform/job/Service-A-MB/job/x%255C..%255Cy/1/api/json",
            "/job/Platform/job/Service-A-MB/job/x%252F%253Bx=/1/api/json",
            "/job/Platform/job/Service-A-MB/1/artifact/x%252F..%252Fbuild",
            "/job/Platform/job/Service-A-MB/1/artifact/..%252F..%252Fbuild",
        )

    @Test
    @Spec("API-01")
    fun `allows read-only allowlisted endpoints within configured jobs`() {
        assertEquals(
            "/whoAmI/api/json",
            ApiPathPolicy.validateAndNormalize("whoAmI/api/json", configuredJobs, allowUnrestrictedApi = false),
        )
        assertEquals(
            "/queue/item/7/api/json",
            ApiPathPolicy.validateAndNormalize("/queue/item/7/api/json", configuredJobs, allowUnrestrictedApi = false),
        )
        assertEquals(
            "/job/Platform/job/CI-Service-A/2/wfapi/describe",
            ApiPathPolicy.validateAndNormalize(
                "/job/Platform/job/CI-Service-A/2/wfapi/describe",
                configuredJobs,
                allowUnrestrictedApi = false,
            ),
        )
        assertEquals(
            "/job/Platform/job/CI-Service-A/2/consoleText",
            ApiPathPolicy.validateAndNormalize(
                "/job/Platform/job/CI-Service-A/2/consoleText",
                configuredJobs,
                allowUnrestrictedApi = false,
            ),
        )
        assertEquals(
            "/job/Platform/job/CI-Service-A/2/logText/progressiveText",
            ApiPathPolicy.validateAndNormalize(
                "/job/Platform/job/CI-Service-A/2/logText/progressiveText",
                configuredJobs,
                allowUnrestrictedApi = false,
            ),
        )
        assertEquals(
            "/job/Platform/job/CI-Service-A/2/testReport/api/json",
            ApiPathPolicy.validateAndNormalize(
                "/job/Platform/job/CI-Service-A/2/testReport/api/json",
                configuredJobs,
                allowUnrestrictedApi = false,
            ),
        )
        // Artifact path containing a folder named `build` or `a..b.txt` is NOT a build trigger or traversal
        assertEquals(
            "/job/Platform/job/CI-Service-A/2/artifact/build/output.jar",
            ApiPathPolicy.validateAndNormalize(
                "/job/Platform/job/CI-Service-A/2/artifact/build/output.jar",
                configuredJobs,
                allowUnrestrictedApi = false,
            ),
        )
        assertEquals(
            "/job/Platform/job/CI-Service-A/2/artifact/a..b.txt",
            ApiPathPolicy.validateAndNormalize(
                "/job/Platform/job/CI-Service-A/2/artifact/a..b.txt",
                configuredJobs,
                allowUnrestrictedApi = false,
            ),
        )
        assertEquals(
            "/job/Platform/job/CI-Service-A/2/execution/node/12/wfapi/log",
            ApiPathPolicy.validateAndNormalize(
                "/job/Platform/job/CI-Service-A/2/execution/node/12/wfapi/log",
                configuredJobs,
                allowUnrestrictedApi = false,
            ),
        )
    }

    @Test
    @Spec("API-01")
    fun `rejects full URLs traversal build triggers and non-allowlisted endpoints`() {
        assertFailsWith<UsageException> {
            ApiPathPolicy.validateAndNormalize("https://jenkins.example.com/whoAmI/api/json", configuredJobs, true)
        }
        assertFailsWith<UsageException> {
            ApiPathPolicy.validateAndNormalize("//evil.example.com/api/json", configuredJobs, true)
        }
        assertFailsWith<UsageException> {
            ApiPathPolicy.validateAndNormalize("/whoAmI/api/json?tree=name", configuredJobs, true)
        }
        assertFailsWith<UsageException> {
            ApiPathPolicy.validateAndNormalize("/job/Platform/job/CI-Service-A/../Secret/api/json", configuredJobs, true)
        }
        assertFailsWith<UsageException> {
            ApiPathPolicy.validateAndNormalize("/job/Platform/job/CI-Service-A/%2e%2e/Secret/api/json", configuredJobs, true)
        }
        assertFailsWith<UsageException> {
            ApiPathPolicy.validateAndNormalize("/job/Platform/job/CI-Service-A/%252e%252e/Secret/api/json", configuredJobs, true)
        }
        assertFailsWith<UsageException> {
            ApiPathPolicy.validateAndNormalize("/job//Platform/job/CI-Service-A/api/json", configuredJobs, true)
        }
        assertFailsWith<UsageException> {
            ApiPathPolicy.validateAndNormalize("/job/Platform\\..\\Secret/api/json", configuredJobs, true)
        }
        assertFailsWith<UsageException> {
            ApiPathPolicy.validateAndNormalize("/queue/cancelItem", configuredJobs, true)
        }
        assertFailsWith<UsageException> {
            ApiPathPolicy.validateAndNormalize("/queue/item/7/cancel", configuredJobs, true)
        }
        assertFailsWith<UsageException> {
            ApiPathPolicy.validateAndNormalize("/job/Platform/job/CI-Service-A/build", configuredJobs, true)
        }
        assertFailsWith<UsageException> {
            ApiPathPolicy.validateAndNormalize("/job/Platform/job/CI-Service-A/buildWithParameters", configuredJobs, true)
        }
        assertFailsWith<UsageException> {
            ApiPathPolicy.validateAndNormalize("/buildByToken/build/api/json", configuredJobs, true)
        }
        assertFailsWith<UsageException> {
            ApiPathPolicy.validateAndNormalize("/script", configuredJobs, true)
        }
        assertFailsWith<UsageException> {
            ApiPathPolicy.validateAndNormalize("/manage", configuredJobs, true)
        }
        // CR-02: reject matrix parameters `;`, `%3B`, branch named `artifact`, and mutating suffixes
        for (bad in listOf(
            "/job/Platform/job/CI-Service-A/build;x=/api/json",
            "/job/Platform/job/CI-Service-A/build%3Bx=/api/json",
            "/job/Platform/job/CI-Service-A/build%253Bx=/api/json",
            "/job/Platform/job/CI-Service-A/job/artifact/build",
            "/job/Platform/job/CI-Service-A/job/artifact/buildWithParameters",
            "/job/Platform/job/CI-Service-A/doDelete/api/json",
            "/job/Platform/job/CI-Service-A/disable/api/json",
            "/job/Platform/job/CI-Service-A/2/stop/api/json",
            "/job/Platform/job/CI-Service-A/polling/api/json",
            "/job/Platform/job/CI-Service-A/14/artifact/..%2F..%2Fbuild",
            "/job/Platform/job/CI-Service-A/14/artifact/..%252F..%252Fbuild",
        )) {
            assertFailsWith<UsageException>("Expected rejection for '$bad'") {
                ApiPathPolicy.validateAndNormalize(bad, configuredJobs, true)
            }
        }
    }

    @Test
    @Spec("API-02")
    fun `scopes root, queue, job, and view paths unless allowUnrestrictedApi is true`() {
        // CR-16: root /api/* and /queue/api/* refused in scoped mode, allowed in unrestricted mode
        for (rootPath in listOf("/api/json", "/api/xml", "/queue/api/json", "/queue/api/xml")) {
            assertFailsWith<UsageException>("Expected scoped rejection for '$rootPath'") {
                ApiPathPolicy.validateAndNormalize(rootPath, configuredJobs, allowUnrestrictedApi = false)
            }
            assertEquals(
                rootPath,
                ApiPathPolicy.validateAndNormalize(rootPath, configuredJobs, allowUnrestrictedApi = true),
            )
        }
        assertFailsWith<UsageException> {
            ApiPathPolicy.validateAndNormalize(
                "/job/Other/job/Secret/api/json",
                configuredJobs,
                allowUnrestrictedApi = false,
            )
        }
        assertFailsWith<UsageException> {
            ApiPathPolicy.validateAndNormalize(
                "/view/All/job/Other/api/json",
                configuredJobs,
                allowUnrestrictedApi = false,
            )
        }
        assertEquals(
            "/job/Other/job/Secret/api/json",
            ApiPathPolicy.validateAndNormalize(
                "/job/Other/job/Secret/api/json",
                configuredJobs,
                allowUnrestrictedApi = true,
            ),
        )
        assertEquals(
            "/view/All/job/Other/api/json",
            ApiPathPolicy.validateAndNormalize(
                "/view/All/job/Other/api/json",
                configuredJobs,
                allowUnrestrictedApi = true,
            ),
        )
    }

    @Test
    @Spec("API-01")
    fun `allows every spike-seed multibranch child segment jnks encodes, also on the redirect guard`() {
        for ((branch, segment) in spikeSeedChildSegments) {
            assertEquals(segment, JenkinsPathEncoder.encodeMultibranchChild(branch), "jnks encoding of '$branch'")
            val buildPath = "/" + JenkinsPathEncoder.buildPath("Platform/Service-A-MB", branch, 1)
            assertEquals("/job/Platform/job/Service-A-MB/job/$segment/1", buildPath)
            for (suffix in listOf("/api/json", "/consoleText", "/wfapi/describe", "/artifact/build/output.jar")) {
                val path = buildPath + suffix
                for (unrestricted in listOf(true, false)) {
                    assertEquals(path, ApiPathPolicy.validateAndNormalize(path, multibranchJobs, unrestricted))
                    assertTrue(
                        ApiPathPolicy.isAllowedReadPathOnBoundOrigin(path, multibranchJobs, unrestricted),
                        "Redirect guard must allow '$path' (unrestricted=$unrestricted)",
                    )
                }
            }
            val childJobPath = "/job/Platform/job/Service-A-MB/job/$segment/api/json"
            assertEquals(childJobPath, ApiPathPolicy.validateAndNormalize(childJobPath, multibranchJobs, false))
        }
    }

    @Test
    @Spec("API-01")
    fun `refuses encoded separators and double-encoded traversal in every mode and on the redirect guard`() {
        for (bad in encodedSeparatorAndTraversalPaths) {
            for (unrestricted in listOf(true, false)) {
                assertFailsWith<UsageException>("Expected rejection for '$bad' (unrestricted=$unrestricted)") {
                    ApiPathPolicy.validateAndNormalize(bad, multibranchJobs, unrestricted)
                }
                assertFalse(
                    ApiPathPolicy.isAllowedReadPathOnBoundOrigin(bad, multibranchJobs, unrestricted),
                    "Redirect guard must refuse '$bad' (unrestricted=$unrestricted)",
                )
            }
        }
        // A twice-decoded `/` never turns a non-read child segment into an allowlisted endpoint.
        assertFailsWith<UsageException> {
            ApiPathPolicy.validateAndNormalize("/job/Platform/job/Service-A-MB/job/feature%252Fx/build", multibranchJobs, true)
        }
        assertFailsWith<UsageException> {
            ApiPathPolicy.validateAndNormalize("/job/Platform/job/Service-A-MB/job/feature%252Fx/1%252Fapi/json", multibranchJobs, true)
        }
    }

    @Test
    @Spec("API-02")
    fun `scoped mode allows multibranch children of a configured job and refuses look-alike or unlisted parents`() {
        assertEquals(
            "/job/Platform/job/Service-A-MB/job/feature%252Fx/1/api/json",
            ApiPathPolicy.validateAndNormalize(
                "/job/Platform/job/Service-A-MB/job/feature%252Fx/1/api/json",
                multibranchJobs,
                allowUnrestrictedApi = false,
            ),
        )
        for (outOfScope in listOf(
            "/job/Platform/job/Other-MB/job/feature%252Fx/1/api/json",
            "/job/Platform/job/Service-A-MB%252Fx/api/json",
            "/job/Platform/job/Service-A-MB-Evil/job/feature%252Fx/1/api/json",
        )) {
            assertFailsWith<UsageException>("Expected scoped rejection for '$outOfScope'") {
                ApiPathPolicy.validateAndNormalize(outOfScope, multibranchJobs, allowUnrestrictedApi = false)
            }
            assertFalse(ApiPathPolicy.isAllowedReadPathOnBoundOrigin(outOfScope, multibranchJobs, allowUnrestrictedApi = false))
        }
    }

    @Test
    @Spec("API-01", "API-02")
    fun `jnks api follows a same-origin redirect to a multibranch child but refuses one to double-encoded traversal`() =
        runBlocking {
            val child = "/job/Platform/job/Service-A-MB/job/feature%252Fx"
            val mock =
                givenJenkins("https://jenkins.example.com") {
                    redirect("$child/lastBuild/api/json", "https://jenkins.example.com$child/1/api/json")
                    rawEndpoint("$child/1/api/json", """{"number":1}""")
                    redirect("$child/2/api/json", "https://jenkins.example.com/job/Platform/job/Service-A-MB/job/x%252F..%252Fbuild/1/api/json")
                }

            JenkinsClient(
                config = JenkinsConnectionConfig("https://jenkins.example.com", "jdoe", "secret-token"),
                engine = mock.engine,
            ).use { client ->
                val out = ByteArrayOutputStream()
                val ok = client.streamRawApiGet("$child/lastBuild/api/json", emptyMap(), multibranchJobs, false, out)
                assertEquals(200, ok.statusCode)
                assertEquals("""{"number":1}""", out.toString(StandardCharsets.UTF_8))
                assertEquals("https://jenkins.example.com$child/1/api/json", mock.recordedRequests.last().url)

                val ex =
                    assertFailsWith<RuntimeJnksException> {
                        client.streamRawApiGet("$child/2/api/json", emptyMap(), multibranchJobs, false, ByteArrayOutputStream())
                    }
                assertTrue(ex.message.contains("Refusing redirect"))
                assertTrue(mock.recordedRequests.none { "x%252F..%252Fbuild" in it.url })
            }
        }
}

package io.jkscli.jenkins

import io.jkscli.core.model.Spec
import io.jkscli.core.model.UsageException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ApiPathPolicyTest {
    private val configuredJobs = listOf("Platform/CI-Service-A", "Platform/Test/Service-A-E2E")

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
}

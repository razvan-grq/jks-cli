package io.jkscli.jenkins

import io.jkscli.core.model.UsageException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ApiPathPolicyTest {
    private val configuredJobs = listOf("Platform/CI-Service-A", "Platform/Test/Service-A-E2E")

    @Test
    fun `allows read-only allowlisted endpoints within configured jobs`() {
        assertEquals(
            "/api/json",
            ApiPathPolicy.validateAndNormalize("/api/json", configuredJobs, allowUnrestrictedApi = false),
        )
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
        // Artifact path containing a folder named `build` is NOT a build trigger endpoint
        assertEquals(
            "/job/Platform/job/CI-Service-A/2/artifact/build/output.jar",
            ApiPathPolicy.validateAndNormalize(
                "/job/Platform/job/CI-Service-A/2/artifact/build/output.jar",
                configuredJobs,
                allowUnrestrictedApi = false,
            ),
        )
    }

    @Test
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
    }

    @Test
    fun `scopes job and view paths to configured jobs unless allowUnrestrictedApi is true`() {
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

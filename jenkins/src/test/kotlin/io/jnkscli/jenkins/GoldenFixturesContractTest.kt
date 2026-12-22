package io.jnkscli.jenkins

import io.jnkscli.core.model.CauseKind
import io.jnkscli.core.model.DownstreamMatcher
import io.jnkscli.core.model.RunStatus
import io.jnkscli.jenkins.fixtures.GoldenFixtures
import io.jnkscli.jenkins.fixtures.givenJenkins
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Contract tests validating every JenkinsClient decoder against all 11 real Jenkins 2.580.3 LTS
 * golden JSON fixtures captured during Phase 0 (served under context prefix `--prefix=/jenkins`).
 */
class GoldenFixturesContractTest {
    @Test
    fun `decodes all 11 Phase 0 golden fixtures accurately with context prefix`() =
        runBlocking {
            val mock =
                givenJenkins("http://127.0.0.1:18080/jenkins") {
                    rawEndpoint("/whoAmI/api/json", GoldenFixtures.load(GoldenFixtures.WHOAMI))
                    rawEndpoint("/job/Platform/job/Unbuilt-Branch/api/json", GoldenFixtures.load(GoldenFixtures.JOB_UNBUILT))
                    rawEndpoint(
                        "/job/Platform/job/CI-Service-A/api/json",
                        GoldenFixtures.load(GoldenFixtures.JOB_PARAMETER_DEFINITIONS),
                    )
                    rawEndpoint("/queue/item/7/api/json", GoldenFixtures.load(GoldenFixtures.QUEUE_ITEM_WAITING))
                    rawEndpoint("/queue/item/8/api/json", GoldenFixtures.load(GoldenFixtures.QUEUE_ITEM_ASSIGNED))
                    rawEndpoint("/queue/item/11/api/json", GoldenFixtures.load(GoldenFixtures.QUEUE_ITEM_CANCELLED))
                    rawEndpoint("/job/Platform/job/CI-Service-A/2/api/json", GoldenFixtures.load(GoldenFixtures.RUN_PARENT))
                    rawEndpoint("/job/Platform/job/Service-A-E2E/2/api/json", GoldenFixtures.load(GoldenFixtures.RUN_DOWNSTREAM))
                    rawEndpoint("/job/Platform/job/CI-Service-A/2/wfapi/describe", GoldenFixtures.load(GoldenFixtures.WFAPI_DESCRIBE))
                    rawEndpoint("/job/Platform/job/CI-Service-A/2/testReport/api/json", GoldenFixtures.load(GoldenFixtures.TEST_REPORT))
                    rawEndpoint("/job/Platform/api/json", GoldenFixtures.load(GoldenFixtures.FOLDER_BATCH_TREE))
                }

            val client =
                JenkinsClient(
                    config =
                        JenkinsConnectionConfig(
                            baseUrl = "http://127.0.0.1:18080/jenkins",
                            user = "jdoe",
                            token = "token-123",
                            allowInsecureLocalhost = true,
                        ),
                    engine = mock.engine,
                )

            client.use {
                // 1. whoami.json
                val who = it.whoAmI()
                assertEquals("jdoe", who.name)
                assertTrue(who.authenticated)
                assertFalse(who.anonymous)

                // 2. job-unbuilt.json
                assertTrue(it.getJobParameterDefinitions("Platform/Unbuilt-Branch").isEmpty())

                // 3. job-parameter-definitions.json (all 5 types)
                val defs = it.getJobParameterDefinitions("Platform/CI-Service-A")
                assertEquals(5, defs.size)
                assertEquals("ALL", defs.first { d -> d.name == "TEST_FILTER" }.defaultValue)
                assertEquals("true", defs.first { d -> d.name == "RUN_E2E" }.defaultValue)
                assertEquals(listOf("NONE", "STAGING", "PROD"), defs.first { d -> d.name == "TARGET_ENV" }.choices)
                val secretDef = defs.first { d -> d.name == "DEPLOY_SECRET" }
                assertTrue(secretDef.isPassword)
                assertNull(secretDef.defaultValue)

                // 4-6. Queue items: waiting, assigned, cancelled
                val waiting = it.getQueueItem(7L)
                assertEquals(7L, waiting.id)
                assertFalse(waiting.cancelled)
                assertNull(waiting.executableNumber)
                assertTrue(waiting.why!!.contains("quiet period"))

                val assigned = it.getQueueItem(8L)
                assertFalse(assigned.cancelled)
                assertEquals(2, assigned.executableNumber)

                val cancelled = it.getQueueItem(11L)
                assertTrue(cancelled.cancelled)
                assertNull(cancelled.executableNumber)

                // 7. run-parent.json (password omitted/masked, UserIdCause, artifact)
                val parent = it.getRun("Platform/CI-Service-A", buildNumber = 2, profileName = "work", jobDisplayName = "service-a")
                assertEquals("service-a#2", parent.summary.runId)
                assertEquals(RunStatus.SUCCESS, parent.summary.status)
                assertEquals(CauseKind.USER, parent.summary.causes.single().kind)
                assertEquals("jdoe", parent.summary.causes.single().userId)
                assertEquals("build-report.txt", parent.artifacts.single().relativePath)
                val pwParam = parent.parameters.first { p -> p.name == "DEPLOY_SECRET" }
                assertTrue(pwParam.isPassword)
                assertNull(pwParam.value)

                // 8. run-downstream.json (BuildUpstreamCause -> CauseKind.UPSTREAM)
                val downstream = it.getRun("Platform/Service-A-E2E", buildNumber = 2, profileName = "work", jobDisplayName = "service-a-e2e")
                val upCause = downstream.summary.causes.single()
                assertEquals(CauseKind.UPSTREAM, upCause.kind)
                assertEquals("Platform/CI-Service-A", upCause.upstreamProject)
                assertEquals(2, upCause.upstreamBuild)

                // 9. wfapi-describe.json
                val wf = assertNotNull(it.getWfApiDescribe("Platform/CI-Service-A", buildNumber = 2))
                assertEquals(listOf("Build", "Trigger E2E"), wf.stages.map { s -> s.name })

                // 10. test-report.json
                val tests = assertNotNull(it.getTestReport("Platform/CI-Service-A", buildNumber = 2))
                assertEquals(2, tests.summary.passCount)
                assertEquals(0, tests.summary.failCount)
                assertEquals(0, tests.summary.skipCount)
                assertEquals("unit", tests.summary.suites.single().name)

                // 11. folder-batch-tree.json + downstream linking
                val tree =
                    it.getJobTree(
                        jenkinsPath = "Platform",
                        profileName = "work",
                        jobAliasResolver = { path ->
                            when (path) {
                                "Platform/CI-Service-A" -> "service-a"
                                "Platform/Service-A-E2E" -> "service-a-e2e"
                                else -> path
                            }
                        },
                    )
                assertEquals(4, tree.children.size)
                val allRuns = tree.children.flatMap { c -> c.builds }
                val linked =
                    DownstreamMatcher.findDownstreamRuns(
                        parentJobPath = "Platform/CI-Service-A",
                        parentNumber = 2,
                        candidates = allRuns,
                    )
                assertEquals(1, linked.size)
                assertEquals("service-a-e2e#2", linked.single().runId)
            }
        }
}

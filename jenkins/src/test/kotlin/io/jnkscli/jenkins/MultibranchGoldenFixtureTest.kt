package io.jnkscli.jenkins

import io.jnkscli.core.model.CauseKind
import io.jnkscli.core.model.JenkinsPathEncoder
import io.jnkscli.core.model.Spec
import io.jnkscli.jenkins.fixtures.GoldenFixtures
import io.jnkscli.jenkins.fixtures.givenJenkins
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Contract tests backed by REAL multibranch JSON fixtures captured from containerized Jenkins 2.580.3 LTS
 * (`spike/jenkins/docker-compose.yml`) covering all 8 `NameEncoder` branches (`NAMING-02`).
 */
class MultibranchGoldenFixtureTest {
    @Test
    @Spec("NAMING-02", "COMMANDS-03", "RELEASE-02")
    fun `JenkinsClient parses real 8-branch multibranch project tree, queue item, and downstream run fixtures`() = runBlocking {
        val mock =
            givenJenkins("https://jenkins.example.com/jenkins") {
                rawEndpoint(
                    "/job/Platform/job/Service-A-MB/api/json",
                    GoldenFixtures.load("multibranch-project-tree.json"),
                )
                rawEndpoint(
                    "/queue/item/10/api/json",
                    GoldenFixtures.load("multibranch-queue-item.json"),
                )
                rawEndpoint(
                    "/job/Platform/job/Service-A-E2E/1/api/json",
                    GoldenFixtures.load("multibranch-downstream-run.json"),
                )
            }

        JenkinsClient(
            config = JenkinsConnectionConfig("https://jenkins.example.com/jenkins", "jdoe", "tok"),
            engine = mock.engine,
        ).use { client ->
            val expectedBranches =
                setOf(
                    "main",
                    "feature/x",
                    "fix#12",
                    "rel/1.0+b",
                    "feature/add(x)",
                    "team/@scope/pkg",
                    "a=b,c",
                    "feature/übung",
                )

            // 1. Real 8-branch multibranch project tree includes displayName and decodes all 8 branches cleanly
            val tree =
                client.getJobTree(
                    jenkinsPath = "Platform/Service-A-MB",
                    profileName = "dev",
                    jobAliasResolver = { path -> if (path == "Platform/Service-A-MB") "service-a-mb" else path },
                )
            assertEquals(expectedBranches, tree.children.mapNotNull { it.displayName }.toSet())
            assertEquals(expectedBranches, tree.children.flatMap { it.builds }.mapNotNull { it.child }.toSet())

            val runIds = tree.children.flatMap { it.builds }.map { it.runId }.toSet()
            for (branch in expectedBranches) {
                assertTrue("service-a-mb:$branch#1" in runIds, "Missing run ID for branch '$branch'")
            }
            assertTrue("service-a-mb:feature/x#2" in runIds)

            // 2. JenkinsPathEncoder matches Jenkins branch-api `NameEncoder.encode` + HTTP path encoding verbatim
            assertEquals("main", JenkinsPathEncoder.encodeBranchJobName("main"))
            assertEquals("%2E", JenkinsPathEncoder.encodeBranchJobName("."))
            assertEquals("%2E%2E", JenkinsPathEncoder.encodeBranchJobName(".."))
            assertEquals("feature%2Fx", JenkinsPathEncoder.encodeBranchJobName("feature/x"))
            assertEquals("fix%2312", JenkinsPathEncoder.encodeBranchJobName("fix#12"))
            assertEquals("rel%2F1.0+b", JenkinsPathEncoder.encodeBranchJobName("rel/1.0+b"))
            assertEquals("feature%2Fadd(x)", JenkinsPathEncoder.encodeBranchJobName("feature/add(x)"))
            assertEquals("team%2F@scope%2Fpkg", JenkinsPathEncoder.encodeBranchJobName("team/@scope/pkg"))
            assertEquals("a=b,c", JenkinsPathEncoder.encodeBranchJobName("a=b,c"))
            assertEquals("feature%2Fübung", JenkinsPathEncoder.encodeBranchJobName("feature/übung"))

            assertEquals("feature%252Fadd%28x%29", JenkinsPathEncoder.encodeMultibranchChild("feature/add(x)"))
            assertEquals("team%252F%40scope%252Fpkg", JenkinsPathEncoder.encodeMultibranchChild("team/@scope/pkg"))
            assertEquals("a%3Db%2Cc", JenkinsPathEncoder.encodeMultibranchChild("a=b,c"))
            assertEquals("feature%252F%C3%BCbung", JenkinsPathEncoder.encodeMultibranchChild("feature/übung"))

            // 3. Real multibranch queue item preserves double-encoded task.url
            val queueItem = client.getQueueItem(10L)
            assertTrue(queueItem.jobUrl.orEmpty().endsWith("/job/Platform/job/Service-A-MB/job/feature%252Fx/"))

            // 4. Real downstream run triggered by multibranch build carries BuildUpstreamCause
            val dsRun =
                client.getRun(
                    jenkinsJobPath = "Platform/Service-A-E2E",
                    buildNumber = 1,
                    profileName = "dev",
                    jobDisplayName = "service-a-e2e",
                )
            val upstreamCause = dsRun.summary.causes.first { it.kind == CauseKind.UPSTREAM }
            assertEquals("Platform/Service-A-MB/feature%2Fx", upstreamCause.upstreamProject)
            assertEquals(2, upstreamCause.upstreamBuild)
        }
    }
}

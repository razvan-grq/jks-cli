package io.jnkscli.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Spec("COMMANDS-01", "COMMANDS-02", "COMMANDS-03")
class DownstreamAndQueueMatcherTest {
    private val lookup =
        object : ConfiguredJobLookup {
            private val refs =
                listOf(
                    ConfiguredJobRef(alias = "service-a", path = "Platform/CI-Service-A"),
                    ConfiguredJobRef(alias = "deploy", path = "Service"),
                )

            override fun configuredJobRefs(): List<ConfiguredJobRef> = refs

            override fun aliasForJobPath(jobPath: String): String =
                refs.firstOrNull { it.path.equals(jobPath, ignoreCase = true) }?.alias ?: jobPath

            override fun fullPathForJobRef(jobRef: String): String =
                refs.firstOrNull { it.alias == jobRef }?.path ?: jobRef
        }

    @Test
    fun `DownstreamMatcher links encoded multibranch parents and sorts newest first`() {
        val parentKey = DownstreamMatcher.upstreamKey(JenkinsJobPath.of("Platform/CI-Service-A"), "feature/x+1", 12)
        val childDirect =
            RunSummary(
                profile = "work",
                runId = "e2e#40",
                job = "Platform/E2E",
                number = 40,
                status = RunStatus.SUCCESS,
                timestampMillis = 2_000L,
                causes =
                    listOf(
                        BuildCause(
                            kind = CauseKind.UPSTREAM,
                            upstreamProject = "Platform/CI-Service-A/feature%2Fx+1",
                            upstreamBuild = 12,
                        ),
                    ),
            )
        val unrelated =
            RunSummary(
                profile = "work",
                runId = "other#1",
                job = "Platform/Other",
                number = 1,
                status = RunStatus.SUCCESS,
                timestampMillis = 3_000L,
                causes =
                    listOf(
                        BuildCause(kind = CauseKind.UPSTREAM, upstreamProject = "Platform/CI-Service-A/main", upstreamBuild = 12),
                    ),
            )
        val queued =
            RunSummary(
                profile = "work",
                runId = "service-a#q99",
                job = "service-a",
                queueId = 99L,
                status = RunStatus.QUEUED,
                timestampMillis = 1_000L,
            )

        with(DownstreamMatcher) {
            assertTrue(childDirect triggeredBy parentKey)
        }
        val downstream =
            DownstreamMatcher.findDownstreamRuns(
                parentJobPath = "Platform/CI-Service-A",
                parentNumber = 12,
                candidates = listOf(childDirect, unrelated, queued),
                parentChild = "feature/x+1",
            )
        assertEquals(listOf("e2e#40"), downstream.map(DownstreamRunRef::runId))

        val sorted = DownstreamMatcher.sortNewestFirst(listOf(childDirect, unrelated, queued))
        assertEquals(listOf("service-a#q99", "other#1", "e2e#40"), sorted.map(RunSummary::runId))
    }

    @Test
    fun `QueueTaskMatcher verifies job ownership, decodes double-encoded branches, and rejects folder collisions`() {
        val baseUrl = "https://jenkins.example.com/jenkins"
        val branchQueue =
            QueueItem(
                id = 55L,
                jobUrl = "https://jenkins.example.com/jenkins/job/Platform/job/CI-Service-A/job/feature%252Fx/",
                inQueueSinceMillis = 5_000L,
            )
        QueueTaskMatcher.verifyQueueItemMatchesJob(branchQueue, "Platform/CI-Service-A", "feature/x", baseUrl)
        assertFailsWith<UsageException> {
            QueueTaskMatcher.verifyQueueItemMatchesJob(branchQueue, "Platform/CI-Service-A", "main", baseUrl)
        }
        assertFailsWith<UsageException> {
            QueueTaskMatcher.verifyQueueItemMatchesJob(branchQueue, "Other/Job", null, baseUrl)
        }

        val summary = QueueTaskMatcher.queueItemToRunSummary(branchQueue, "work", lookup, baseUrl)
        assertNotNull(summary)
        assertEquals("service-a:feature/x#q55", summary.runId)
        assertEquals(RunStatus.QUEUED, summary.status)

        // `/job/Folder/job/Service` must NEVER match root configured job `Service`.
        val nestedCollision =
            QueueItem(
                id = 56L,
                jobUrl = "https://jenkins.example.com/jenkins/job/Folder/job/Service/",
            )
        assertNull(QueueTaskMatcher.queueItemToRunSummary(nestedCollision, "work", lookup, baseUrl))
        assertFailsWith<UsageException> {
            QueueTaskMatcher.verifyQueueItemMatchesJob(nestedCollision, "Service", null, baseUrl)
        }
    }

    @Test
    fun `QueueTaskMatcher rejects non-matching context paths on root-context and relative task URLs`() {
        val rootBaseUrl = "https://jenkins.example.com"
        val otherContextAbs = QueueItem(id = 60L, jobUrl = "https://jenkins.example.com/other/job/Service/")
        val otherContextRel = QueueItem(id = 61L, jobUrl = "/other/job/Service/")
        val rootRel = QueueItem(id = 62L, jobUrl = "/job/Service/")

        assertNull(QueueTaskMatcher.queueItemToRunSummary(otherContextAbs, "work", lookup, rootBaseUrl))
        assertNull(QueueTaskMatcher.queueItemToRunSummary(otherContextRel, "work", lookup, rootBaseUrl))
        val matched = QueueTaskMatcher.queueItemToRunSummary(rootRel, "work", lookup, rootBaseUrl)
        assertNotNull(matched)
        assertEquals("deploy#q62", matched.runId)
    }
}

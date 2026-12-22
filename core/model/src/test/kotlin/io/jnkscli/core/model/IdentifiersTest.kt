package io.jnkscli.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class IdentifiersTest {
    @Test
    fun `target parses multibranch job, job-only, branch-only, and branches containing hash`() {
        val t1 = Target.parse("service-a:feature/my-branch")
        assertEquals("service-a", t1.job)
        assertEquals("feature/my-branch", t1.child)
        assertEquals("service-a:feature/my-branch", t1.format())

        val t2 = Target.parse("Platform/Service-A:MR-42")
        assertEquals("Platform/Service-A", t2.job)
        assertEquals("MR-42", t2.child)

        // Target commands NEVER split on '#'
        val t3 = Target.parse("service-a:fix#12")
        assertEquals("service-a", t3.job)
        assertEquals("fix#12", t3.child)

        val t4 = Target.parse("service-a")
        assertEquals("service-a", t4.job)
        assertNull(t4.child)
        assertEquals("service-a", t4.format())

        val t5 = Target.parse(":feature/foo")
        assertNull(t5.job)
        assertEquals("feature/foo", t5.child)
        assertEquals(":feature/foo", t5.format())
    }

    @Test
    fun `target rejects blank or dangling colon`() {
        assertFailsWith<UsageException> { Target.parse("") }
        assertFailsWith<UsageException> { Target.parse(":") }
        assertFailsWith<UsageException> { Target.parse("service-a:") }
    }

    @Test
    fun `run id follows strict parse order last hash then first colon then at`() {
        val r1 = RunId.parse("service-a:feature/my-branch#14")
        assertNull(r1.profile)
        assertEquals("service-a", r1.job)
        assertEquals("feature/my-branch", r1.child)
        assertEquals(RunRef.BuildNumber(14), r1.ref)
        assertEquals("service-a:feature/my-branch#14", r1.canonical())

        // Branch name itself contains '#'
        val r2 = RunId.parse("work@service-a:fix#12#99")
        assertEquals("work", r2.profile)
        assertEquals("service-a", r2.job)
        assertEquals("fix#12", r2.child)
        assertEquals(RunRef.BuildNumber(99), r2.ref)
        assertEquals("work@service-a:fix#12#99", r2.canonical())
        assertEquals("service-a:fix#12#99", r2.withoutProfile().canonical())

        // Queued build
        val r3 = RunId.parse("Platform/CI-Service-A:MR-42#q1042")
        assertNull(r3.profile)
        assertEquals("Platform/CI-Service-A", r3.job)
        assertEquals("MR-42", r3.child)
        assertEquals(RunRef.QueueId(1042L), r3.ref)
        assertEquals("Platform/CI-Service-A:MR-42#q1042", r3.canonical())

        // Non-multibranch with profile prefix
        val r4 = RunId.parse("personal@service-a-e2e#3899")
        assertEquals("personal", r4.profile)
        assertEquals("service-a-e2e", r4.job)
        assertNull(r4.child)
        assertEquals(RunRef.BuildNumber(3899), r4.ref)

        // Child containing '@' (must NOT be mistaken for profile separator!)
        val r5 = RunId.parse("service-a:user@branch#5")
        assertNull(r5.profile)
        assertEquals("service-a", r5.job)
        assertEquals("user@branch", r5.child)
        assertEquals(RunRef.BuildNumber(5), r5.ref)
    }

    @Test
    fun `run id rejects malformed identifiers with UsageException`() {
        assertFailsWith<UsageException> { RunId.parse("") }
        assertFailsWith<UsageException> { RunId.parse("service-a") }
        assertFailsWith<UsageException> { RunId.parse("service-a#") }
        assertFailsWith<UsageException> { RunId.parse("#12") }
        assertFailsWith<UsageException> { RunId.parse("service-a#0") }
        assertFailsWith<UsageException> { RunId.parse("service-a#-3") }
        assertFailsWith<UsageException> { RunId.parse("service-a#q0") }
        assertFailsWith<UsageException> { RunId.parse("service-a#abc") }
        assertFailsWith<UsageException> { RunId.parse("service-a:#12") }
        assertFailsWith<UsageException> { RunId.parse("@service-a#12") }
        assertFailsWith<UsageException> { RunId.parse("a@b@service-a#12") }
        assertFailsWith<UsageException> { RunId.parse("bad profile@service-a#12") }
    }

    @Test
    fun `jenkins path encoder encodes folders spaces and double-encodes multibranch children`() {
        assertEquals(
            "job/Platform/job/CI-Service-A",
            JenkinsPathEncoder.jobPath("Platform/CI-Service-A"),
        )
        assertEquals(
            "job/Platform/job/CI-Service-A/job/MR-42/7",
            JenkinsPathEncoder.buildPath("Platform/CI-Service-A", "MR-42", 7),
        )
        assertEquals(
            "job/Platform/job/My%20Service/job/feature%252Fmy-branch/14",
            JenkinsPathEncoder.buildPath("Platform/My Service", "feature/my-branch", 14),
        )
        assertEquals(
            "queue/item/7",
            JenkinsPathEncoder.queueItemPath(7L),
        )
    }

    @Test
    fun `job reference contract unifies Target and RunId formatting and profile stripping`() {
        val refs: List<JobReference> =
            listOf(
                Target.parse("service-a:feature/my-branch"),
                RunId.parse("work@service-a:feature/my-branch#14"),
            )

        assertEquals(
            listOf("service-a:feature/my-branch", "work@service-a:feature/my-branch#14"),
            refs.map { it.canonical() },
        )
        assertEquals(
            listOf("service-a:feature/my-branch", "service-a:feature/my-branch#14"),
            refs.map { it.withoutProfile().canonical() },
        )
    }
}

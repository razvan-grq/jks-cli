package io.jnkscli.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Spec("COMMANDS-05")
class TimestampWaitParserTest {
    @Test
    fun `measures exact wait from real bracketed Pipeline log ignoring Still waiting and app logs`() {
        val log =
            """
            [2026-12-16T06:21:47.000Z] [Pipeline] stage
            [2026-12-16T06:21:47.001Z] [Pipeline] { (Build)
            [2026-12-16T06:21:47.434Z] [Pipeline] node
            [2026-12-16T06:22:02.439Z] Still waiting to schedule task
            [2026-12-16T06:22:02.440Z] ‘aws-spare’ is offline
            [2026-12-16T06:27:01.787Z] Running on aws-spare i-074ca1234 in /jenkins/workspace/service-a
            [2026-12-16T06:27:05.000Z] INFO SpringContext - Waiting for workers to finish.
            [2026-12-16T06:27:10.000Z] [Pipeline] }
            [2026-12-16T06:27:10.001Z] [Pipeline] // node
            [2026-12-16T06:27:10.002Z] [Pipeline] }
            [2026-12-16T06:27:10.003Z] [Pipeline] // stage
            """.trimIndent()

        val result = TimestampWaitParser.parse(log)
        assertTrue(result.hasTimestamps)
        // 06:27:01.787 - 06:21:47.434 = 5m 14.353s = 314_353 ms
        assertEquals(314_353L, result.stageWaitMillis["Build"])
        assertEquals(314_353L, result.totalWaitMillis)
        assertNull(result.unscopedWaitMillis)
    }

    @Test
    fun `supports unbracketed Timestamper API format and unscoped top-level node`() {
        val log =
            """
            2026-12-17T14:02:27.471Z  [Pipeline] node
            2026-12-17T14:02:30.971Z  Running on built-in in /var/jenkins_home/workspace/CI-Service-A
            2026-12-17T14:02:31.000Z  [Pipeline] {
            2026-12-17T14:02:31.010Z  [Pipeline] stage
            2026-12-17T14:02:31.011Z  [Pipeline] { (Build)
            2026-12-17T14:02:35.000Z  [Pipeline] }
            2026-12-17T14:02:35.001Z  [Pipeline] // stage
            2026-12-17T14:02:35.002Z  [Pipeline] }
            2026-12-17T14:02:35.003Z  [Pipeline] // node
            """.trimIndent()

        val result = TimestampWaitParser.parse(log)
        assertTrue(result.hasTimestamps)
        assertEquals(3_500L, result.unscopedWaitMillis)
        assertEquals(3_500L, result.totalWaitMillis)
        assertTrue(result.stageWaitMillis.isEmpty())
    }

    @Test
    fun `degrades cleanly to null when timestamps are absent`() {
        val log =
            """
            [Pipeline] stage
            [Pipeline] { (Build)
            [Pipeline] node
            Running on agent-1 in /workspace
            [Pipeline] }
            [Pipeline] // stage
            """.trimIndent()

        val result = TimestampWaitParser.parse(log)
        assertFalse(result.hasTimestamps)
        assertNull(result.totalWaitMillis)
        assertNull(result.unscopedWaitMillis)
        assertTrue(result.stageWaitMillis.isEmpty())
    }

    @Test
    fun `interleaved untimestamped node request taints active queue instead of stealing later timestamped wait`() {
        val log =
            """
            [2026-12-16T06:20:00.000Z] [Pipeline] stage
            [2026-12-16T06:20:00.001Z] [Pipeline] { (Build)
            [2026-12-16T06:20:01.000Z] [Pipeline] node
            [Pipeline] node
            [2026-12-16T06:20:05.000Z] Running on agent-1 in /workspace
            [2026-12-16T06:20:06.000Z] [Pipeline] }
            [2026-12-16T06:20:06.001Z] [Pipeline] // stage
            """.trimIndent()

        val result = TimestampWaitParser.parse(log)
        assertTrue(result.hasTimestamps)
        assertNull(result.totalWaitMillis)
        assertNull(result.stageWaitMillis["Build"])

        // Untimestamped `[Pipeline] node` before any timestamped node also taints later waits (empty queue).
        val leadingUntimestamped =
            """
            [Pipeline] node
            [2026-12-16T06:20:04.000Z] [Pipeline] node
            [2026-12-16T06:20:05.000Z] Running on agent-1 in /workspace
            """.trimIndent()
        val leadingRes = TimestampWaitParser.parse(leadingUntimestamped)
        assertTrue(leadingRes.hasTimestamps)
        assertNull(leadingRes.totalWaitMillis)
    }

    @Test
    fun `parallel interleaved nodes degrade cleanly to null while sequential stages before and after stay exact`() {
        val log =
            """
            [2026-12-16T06:20:00.000Z] [Pipeline] stage
            [2026-12-16T06:20:00.001Z] [Pipeline] { (Build)
            [2026-12-16T06:20:00.010Z] [Pipeline] node
            [2026-12-16T06:20:05.010Z] Running on agent-1 in /ws
            [2026-12-16T06:20:10.000Z] [Pipeline] }
            [2026-12-16T06:20:10.001Z] [Pipeline] // node
            [2026-12-16T06:20:10.002Z] [Pipeline] }
            [2026-12-16T06:20:10.003Z] [Pipeline] // stage
            [2026-12-16T06:20:10.004Z] [Pipeline] stage
            [2026-12-16T06:20:10.005Z] [Pipeline] { (Parallel Tests)
            [2026-12-16T06:20:10.006Z] [Pipeline] parallel
            [2026-12-16T06:20:10.007Z] [Pipeline] { (Branch: Unit)
            [2026-12-16T06:20:10.008Z] [Pipeline] { (Branch: Integration)
            [2026-12-16T06:20:10.010Z] [Pipeline] stage
            [2026-12-16T06:20:10.011Z] [Pipeline] { (Unit)
            [2026-12-16T06:20:10.012Z] [Pipeline] stage
            [2026-12-16T06:20:10.013Z] [Pipeline] { (Integration)
            [2026-12-16T06:20:10.020Z] [Pipeline] node
            [2026-12-16T06:20:10.025Z] [Pipeline] node
            [2026-12-16T06:20:20.025Z] Running on agent-2 in /ws2
            [2026-12-16T06:20:25.020Z] Running on agent-3 in /ws3
            [2026-12-16T06:20:30.000Z] [Pipeline] }
            [2026-12-16T06:20:30.001Z] [Pipeline] // node
            [2026-12-16T06:20:30.002Z] [Pipeline] }
            [2026-12-16T06:20:30.003Z] [Pipeline] // stage
            [2026-12-16T06:20:30.004Z] [Pipeline] }
            [2026-12-16T06:20:30.005Z] [Pipeline] // parallel
            [2026-12-16T06:20:30.006Z] [Pipeline] }
            [2026-12-16T06:20:30.007Z] [Pipeline] // stage
            [2026-12-16T06:20:31.000Z] [Pipeline] stage
            [2026-12-16T06:20:31.001Z] [Pipeline] { (Package)
            [2026-12-16T06:20:31.010Z] [Pipeline] node
            [2026-12-16T06:20:33.510Z] Running on agent-4 in /ws4
            [2026-12-16T06:20:40.000Z] [Pipeline] }
            [2026-12-16T06:20:40.001Z] [Pipeline] // node
            [2026-12-16T06:20:40.002Z] [Pipeline] }
            [2026-12-16T06:20:40.003Z] [Pipeline] // stage
            """.trimIndent()

        val result = TimestampWaitParser.parse(log)
        assertTrue(result.hasTimestamps)
        assertEquals(5_000L, result.stageWaitMillis["Build"])
        assertTrue(result.stageWaitMillis.containsKey("Unit"))
        assertNull(result.stageWaitMillis["Unit"])
        assertTrue(result.stageWaitMillis.containsKey("Integration"))
        assertNull(result.stageWaitMillis["Integration"])
        assertEquals(2_500L, result.stageWaitMillis["Package"])
        assertNull(result.totalWaitMillis)
    }

    @Test
    fun `parses non-UTC timezone offsets`() {
        val log =
            """
            [2026-12-16T08:21:47.000+0200] [Pipeline] stage
            [2026-12-16T08:21:47.001+0200] [Pipeline] { (Deploy)
            [2026-12-16T08:21:47.500+02:00] [Pipeline] node
            [2026-12-16T08:21:50.250+02:00] Running on runner-1 in /ws
            """.trimIndent()

        val result = TimestampWaitParser.parse(log)
        assertTrue(result.hasTimestamps)
        assertEquals(2_750L, result.stageWaitMillis["Deploy"])
    }

    @Test
    fun `unclosed node wait at EOF degrades affected stage and total to null`() {
        val log =
            """
            [2026-12-16T06:21:47.000Z] [Pipeline] stage
            [2026-12-16T06:21:47.001Z] [Pipeline] { (Build)
            [2026-12-16T06:21:47.434Z] [Pipeline] node
            [2026-12-16T06:22:02.439Z] Still waiting to schedule task
            """.trimIndent()

        val result = TimestampWaitParser.parse(log)
        assertTrue(result.hasTimestamps)
        assertTrue(result.stageWaitMillis.containsKey("Build"))
        assertNull(result.stageWaitMillis["Build"])
        assertNull(result.totalWaitMillis)
    }
}

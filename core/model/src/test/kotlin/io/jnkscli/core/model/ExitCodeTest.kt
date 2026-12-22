package io.jnkscli.core.model

import kotlin.test.Test
import kotlin.test.assertEquals

class ExitCodeTest {
    @Test
    fun `highestSeverity respects SPEC Section 4 precedence`() {
        assertEquals(ExitCode.SUCCESS, ExitCode.highestSeverity(emptyList()))
        assertEquals(ExitCode.NOTHING_TO_WATCH, ExitCode.highestSeverity(listOf(ExitCode.SUCCESS, ExitCode.NOTHING_TO_WATCH)))
        assertEquals(ExitCode.QUEUE_CANCELLED, ExitCode.highestSeverity(listOf(ExitCode.NOTHING_TO_WATCH, ExitCode.QUEUE_CANCELLED)))
        assertEquals(ExitCode.BUILD_NOT_BUILT, ExitCode.highestSeverity(listOf(ExitCode.QUEUE_CANCELLED, ExitCode.BUILD_NOT_BUILT)))
        assertEquals(ExitCode.BUILD_ABORTED, ExitCode.highestSeverity(listOf(ExitCode.BUILD_NOT_BUILT, ExitCode.BUILD_ABORTED)))
        assertEquals(ExitCode.BUILD_UNSTABLE, ExitCode.highestSeverity(listOf(ExitCode.BUILD_ABORTED, ExitCode.BUILD_UNSTABLE)))
        assertEquals(ExitCode.BUILD_FAILURE, ExitCode.highestSeverity(listOf(ExitCode.BUILD_UNSTABLE, ExitCode.BUILD_FAILURE)))
        assertEquals(ExitCode.WATCH_TIMEOUT, ExitCode.highestSeverity(listOf(ExitCode.BUILD_FAILURE, ExitCode.WATCH_TIMEOUT)))
        assertEquals(ExitCode.USAGE_OR_VALIDATION, ExitCode.highestSeverity(listOf(ExitCode.WATCH_TIMEOUT, ExitCode.USAGE_OR_VALIDATION)))
        assertEquals(ExitCode.RUNTIME_ERROR, ExitCode.highestSeverity(listOf(ExitCode.AUTH_FAILED, ExitCode.BUILD_FAILURE, ExitCode.RUNTIME_ERROR)))
    }

    @Test
    fun `fromRunStatus maps all run states`() {
        assertEquals(ExitCode.SUCCESS, ExitCode.fromRunStatus(RunStatus.SUCCESS))
        assertEquals(ExitCode.BUILD_FAILURE, ExitCode.fromRunStatus(RunStatus.FAILURE))
        assertEquals(ExitCode.BUILD_UNSTABLE, ExitCode.fromRunStatus(RunStatus.UNSTABLE))
        assertEquals(ExitCode.BUILD_ABORTED, ExitCode.fromRunStatus(RunStatus.ABORTED))
        assertEquals(ExitCode.BUILD_NOT_BUILT, ExitCode.fromRunStatus(RunStatus.NOT_BUILT))
        assertEquals(ExitCode.WATCH_TIMEOUT, ExitCode.fromRunStatus(RunStatus.RUNNING))
        assertEquals(ExitCode.WATCH_TIMEOUT, ExitCode.fromRunStatus(RunStatus.QUEUED))
    }
}

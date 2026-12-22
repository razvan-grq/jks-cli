package io.jnkscli.jenkins

import io.jnkscli.core.model.QueueItem
import io.jnkscli.core.model.StageSummary
import io.jnkscli.core.model.TestReportSummary
import io.jnkscli.core.model.TestSuiteSummary
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal data class QueueTaskDto(
    val name: String? = null,
    val url: String? = null,
)

@Serializable
internal data class QueueExecutableDto(
    val number: Int? = null,
    val url: String? = null,
)

@Serializable
internal data class QueueItemDto(
    @SerialName("_class")
    val clazz: String? = null,
    val id: Long = 0L,
    val why: String? = null,
    val blocked: Boolean = false,
    val buildable: Boolean = false,
    val stuck: Boolean = false,
    val cancelled: Boolean = false,
    val inQueueSince: Long? = null,
    val task: QueueTaskDto? = null,
    val executable: QueueExecutableDto? = null,
    val actions: List<ActionDto> = emptyList(),
) {
    fun toDomain(): QueueItem =
        QueueItem(
            id = id,
            jobName = task?.name,
            jobUrl = task?.url,
            why = why,
            blocked = blocked,
            buildable = buildable,
            stuck = stuck,
            cancelled = cancelled,
            inQueueSinceMillis = inQueueSince,
            executableNumber = executable?.number,
            executableUrl = executable?.url,
            causes = actions.flatMap { it.causes.orEmpty() }.map(CauseDto::toDomain),
            parameters = actions.flatMap { it.parameters.orEmpty() }.map(ParameterValueDto::toDomain),
        )
}

@Serializable
internal data class QueueListDto(
    val items: List<QueueItemDto> = emptyList(),
)

@Serializable
internal data class WfApiStageDto(
    val id: String = "",
    val name: String = "",
    val status: String = "",
    val startTimeMillis: Long = 0L,
    val durationMillis: Long = 0L,
    val pauseDurationMillis: Long = 0L,
) {
    fun toDomain(): StageSummary =
        StageSummary(
            id = id,
            name = name,
            status = status,
            startTimeMillis = startTimeMillis,
            durationMillis = durationMillis,
            pauseDurationMillis = pauseDurationMillis,
            nodeWaitMillis = null,
        )
}

@Serializable
internal data class WfApiDescribeDto(
    val id: String = "",
    val name: String = "",
    val status: String = "",
    val startTimeMillis: Long = 0L,
    val endTimeMillis: Long = 0L,
    val durationMillis: Long = 0L,
    val queueDurationMillis: Long = 0L,
    val pauseDurationMillis: Long = 0L,
    val stages: List<WfApiStageDto> = emptyList(),
)

@Serializable
internal data class TestCaseDto(
    val status: String = "",
    val skipped: Boolean = false,
)

@Serializable
internal data class TestSuiteDto(
    val name: String = "",
    val duration: Double = 0.0,
    val cases: List<TestCaseDto> = emptyList(),
) {
    fun toDomain(): TestSuiteSummary {
        var passed = 0
        var failed = 0
        var skipped = 0
        for (c in cases) {
            when {
                c.skipped || c.status.equals("SKIPPED", ignoreCase = true) -> skipped++
                c.status.equals("PASSED", ignoreCase = true) ||
                    c.status.equals("FIXED", ignoreCase = true) -> passed++
                else -> failed++
            }
        }
        return TestSuiteSummary(
            name = name,
            durationSeconds = duration,
            passCount = passed,
            failCount = failed,
            skipCount = skipped,
        )
    }
}

@Serializable
internal data class TestReportDto(
    val passCount: Int = 0,
    val failCount: Int = 0,
    val skipCount: Int = 0,
    val duration: Double = 0.0,
    val suites: List<TestSuiteDto> = emptyList(),
) {
    fun toDomain(): TestReportSummary =
        TestReportSummary(
            passCount = passCount,
            failCount = failCount,
            skipCount = skipCount,
            totalCount = passCount + failCount + skipCount,
            durationSeconds = duration,
            suites = suites.map(TestSuiteDto::toDomain),
        )
}

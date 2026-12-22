package io.jnkscli.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

const val JSON_SCHEMA_VERSION: Int = 1

@Serializable
@Spec("COMMANDS-07")
enum class RunStatus(
    val wireName: String,
) {
    @SerialName("queued")
    QUEUED("queued"),

    @SerialName("running")
    RUNNING("running"),

    @SerialName("success")
    SUCCESS("success"),

    @SerialName("failure")
    FAILURE("failure"),

    @SerialName("unstable")
    UNSTABLE("unstable"),

    @SerialName("aborted")
    ABORTED("aborted"),

    @SerialName("not_built")
    NOT_BUILT("not_built"),
    ;

    val isActive: Boolean
        get() = this == QUEUED || this == RUNNING

    companion object {
        fun parse(raw: String): RunStatus {
            val normalized = raw.trim().lowercase()
            return entries.firstOrNull { it.wireName == normalized }
                ?: throw UsageException(
                    "Invalid status '$raw': expected one of ${entries.joinToString(", ", transform = RunStatus::wireName)}",
                )
        }

        fun fromJenkins(
            building: Boolean,
            result: String?,
        ): RunStatus {
            if (building) {
                return RUNNING
            }
            if (result == null) {
                // COMMANDS-07: never fabricate NOT_BUILT when Jenkins omits result on a non-building run;
                // exit 15 (allowing `run watch` transient retry in case Jenkins is mid-finalization).
                throw RuntimeJnksException(
                    "Jenkins returned building=false with null result (incomplete or transient build state)",
                )
            }
            return when (result.uppercase()) {
                "SUCCESS" -> SUCCESS
                "FAILURE" -> FAILURE
                "UNSTABLE" -> UNSTABLE
                "ABORTED" -> ABORTED
                "NOT_BUILT" -> NOT_BUILT
                else -> throw RuntimeJnksException("Jenkins returned unrecognized build result '$result'")
            }
        }
    }
}

@Serializable
enum class CauseKind {
    @SerialName("user")
    USER,

    @SerialName("upstream")
    UPSTREAM,

    @SerialName("scm")
    SCM,

    @SerialName("replay")
    REPLAY,

    @SerialName("other")
    OTHER,
}

@Serializable
data class BuildCause(
    val kind: CauseKind,
    @SerialName("short_description")
    val shortDescription: String? = null,
    @SerialName("user_id")
    val userId: String? = null,
    @SerialName("user_name")
    val userName: String? = null,
    @SerialName("upstream_project")
    val upstreamProject: String? = null,
    @SerialName("upstream_build")
    val upstreamBuild: Int? = null,
    @SerialName("upstream_url")
    val upstreamUrl: String? = null,
)

@Serializable
data class BuildParameter(
    val name: String,
    val value: String? = null,
    val type: String? = null,
    @SerialName("is_password")
    val isPassword: Boolean = false,
)

@Serializable
data class ParameterDefinition(
    val name: String,
    val type: String,
    val description: String? = null,
    @SerialName("default_value")
    val defaultValue: String? = null,
    val choices: List<String> = emptyList(),
    @SerialName("is_password")
    val isPassword: Boolean = false,
)

@Serializable
data class StageSummary(
    val id: String,
    val name: String,
    val status: String,
    @SerialName("start_time_millis")
    val startTimeMillis: Long,
    @SerialName("duration_millis")
    val durationMillis: Long,
    @SerialName("pause_duration_millis")
    val pauseDurationMillis: Long = 0L,
    @SerialName("node_wait_millis")
    val nodeWaitMillis: Long? = null,
)

@Serializable
data class TestSuiteSummary(
    val name: String,
    @SerialName("duration_seconds")
    val durationSeconds: Double = 0.0,
    @SerialName("pass_count")
    val passCount: Int = 0,
    @SerialName("fail_count")
    val failCount: Int = 0,
    @SerialName("skip_count")
    val skipCount: Int = 0,
)

@Serializable
data class TestReportSummary(
    @SerialName("pass_count")
    val passCount: Int,
    @SerialName("fail_count")
    val failCount: Int,
    @SerialName("skip_count")
    val skipCount: Int,
    @SerialName("total_count")
    val totalCount: Int = passCount + failCount + skipCount,
    @SerialName("duration_seconds")
    val durationSeconds: Double = 0.0,
    val suites: List<TestSuiteSummary> = emptyList(),
)

@Serializable
data class ArtifactInfo(
    @SerialName("file_name")
    val fileName: String,
    @SerialName("display_path")
    val displayPath: String,
    @SerialName("relative_path")
    val relativePath: String,
)

@Serializable
data class DownstreamRunRef(
    @SerialName("run_id")
    val runId: String,
    @SerialName("job_path")
    val jobPath: String,
    val number: Int,
    val status: RunStatus,
    val url: String? = null,
)

@Serializable
@Spec("COMMANDS-02", "TRIGGER-04", "TRIGGER-06")
data class ChangeRequestInfo(
    val id: String,
    @SerialName("source_branch")
    val sourceBranch: String? = null,
    @SerialName("target_branch")
    val targetBranch: String? = null,
    val title: String? = null,
    val url: String? = null,
    @SerialName("is_fork")
    val isFork: Boolean = false,
)

@Serializable
@Spec("TRIGGER-05")
data class TriggerResult(
    @SerialName("queue_id")
    val queueId: Long,
    @SerialName("queue_url")
    val queueUrl: String,
)

@Serializable
data class RunSummary(
    val profile: String,
    @SerialName("run_id")
    val runId: String,
    val job: String,
    val child: String? = null,
    val title: String? = null,
    val number: Int? = null,
    @SerialName("queue_id")
    val queueId: Long? = null,
    val status: RunStatus,
    val url: String? = null,
    @SerialName("timestamp_millis")
    val timestampMillis: Long? = null,
    @SerialName("duration_millis")
    val durationMillis: Long? = null,
    @SerialName("estimated_duration_millis")
    val estimatedDurationMillis: Long? = null,
    val causes: List<BuildCause> = emptyList(),
    val downstream: List<DownstreamRunRef> = emptyList(),
)

@Serializable
data class QueueItem(
    val id: Long,
    @SerialName("job_name")
    val jobName: String? = null,
    @SerialName("job_url")
    val jobUrl: String? = null,
    val why: String? = null,
    val blocked: Boolean = false,
    val buildable: Boolean = false,
    val stuck: Boolean = false,
    val cancelled: Boolean = false,
    @SerialName("in_queue_since_millis")
    val inQueueSinceMillis: Long? = null,
    @SerialName("executable_number")
    val executableNumber: Int? = null,
    @SerialName("executable_url")
    val executableUrl: String? = null,
    val causes: List<BuildCause> = emptyList(),
    val parameters: List<BuildParameter> = emptyList(),
) {
    fun toRunStatus(): RunStatus =
        when {
            cancelled -> RunStatus.ABORTED
            executableNumber != null -> RunStatus.RUNNING
            else -> RunStatus.QUEUED
        }
}

@Serializable
data class WhoAmI(
    val name: String,
    val authenticated: Boolean,
    val anonymous: Boolean,
    val authorities: List<String> = emptyList(),
)

@Serializable
data class SavedRunMetadata(
    @SerialName("schema_version")
    val schemaVersion: Int = JSON_SCHEMA_VERSION,
    val profile: String,
    @SerialName("run_id")
    val runId: String,
    val url: String,
    val status: RunStatus,
    @SerialName("timestamp_millis")
    val timestampMillis: Long,
    @SerialName("duration_millis")
    val durationMillis: Long,
    val partial: Boolean = false,
    val parameters: Map<String, String?> = emptyMap(),
    val causes: List<BuildCause> = emptyList(),
    @SerialName("downstream_run_ids")
    val downstreamRunIds: List<String> = emptyList(),
    @SerialName("skipped_artifacts")
    val skippedArtifacts: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
)

@Serializable
data class SavedRunSummary(
    @SerialName("schema_version")
    val schemaVersion: Int = JSON_SCHEMA_VERSION,
    val profile: String,
    @SerialName("run_id")
    val runId: String,
    val status: RunStatus,
    @SerialName("duration_millis")
    val durationMillis: Long,
    @SerialName("total_node_wait_millis")
    val totalNodeWaitMillis: Long? = null,
    @SerialName("unscoped_node_wait_millis")
    val unscopedNodeWaitMillis: Long? = null,
    val stages: List<StageSummary> = emptyList(),
    @SerialName("test_report")
    val testReport: TestReportSummary? = null,
)

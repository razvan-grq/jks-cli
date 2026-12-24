package io.jnkscli.cli

import io.jnkscli.core.model.ArtifactInfo
import io.jnkscli.core.model.BuildCause
import io.jnkscli.core.model.DownstreamRunRef
import io.jnkscli.core.model.JSON_SCHEMA_VERSION
import io.jnkscli.core.model.QueueItem
import io.jnkscli.core.model.RunStatus
import io.jnkscli.core.model.RunSummary
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.StageSummary
import io.jnkscli.core.model.TestReportSummary
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Spec("CLI-02")
@Serializable
data class AuthStatusJson(
    @SerialName("schema_version")
    val schemaVersion: Int = JSON_SCHEMA_VERSION,
    val profile: String,
    val url: String,
    val user: String,
    @SerialName("resolved_user")
    val resolvedUser: String,
    val authenticated: Boolean,
)

@Serializable
data class AuthLogoutJson(
    @SerialName("schema_version")
    val schemaVersion: Int = JSON_SCHEMA_VERSION,
    val profile: String,
    val removed: Boolean,
)

@Serializable
data class ProfileEntryJson(
    val name: String,
    val url: String,
    val user: String,
    @SerialName("job_count")
    val jobCount: Int,
    @SerialName("is_default")
    val isDefault: Boolean,
)

@Serializable
data class ProfileListJson(
    @SerialName("schema_version")
    val schemaVersion: Int = JSON_SCHEMA_VERSION,
    @SerialName("default_profile")
    val defaultProfile: String? = null,
    val profiles: List<ProfileEntryJson>,
)

@Serializable
data class ProfileUseJson(
    @SerialName("schema_version")
    val schemaVersion: Int = JSON_SCHEMA_VERSION,
    @SerialName("default_profile")
    val defaultProfile: String,
)

@Serializable
data class RunListJson(
    @SerialName("schema_version")
    val schemaVersion: Int = JSON_SCHEMA_VERSION,
    val profile: String,
    val runs: List<RunSummary>,
    val warnings: List<String> = emptyList(),
)

@Serializable
data class RunViewJson(
    @SerialName("schema_version")
    val schemaVersion: Int = JSON_SCHEMA_VERSION,
    val profile: String,
    @SerialName("run_id")
    val runId: String,
    val status: RunStatus,
    val url: String? = null,
    @SerialName("timestamp_millis")
    val timestampMillis: Long? = null,
    @SerialName("duration_millis")
    val durationMillis: Long? = null,
    @SerialName("total_node_wait_millis")
    val totalNodeWaitMillis: Long? = null,
    @SerialName("unscoped_node_wait_millis")
    val unscopedNodeWaitMillis: Long? = null,
    val causes: List<BuildCause> = emptyList(),
    val stages: List<StageSummary> = emptyList(),
    @SerialName("test_report")
    val testReport: TestReportSummary? = null,
    val downstream: List<DownstreamRunRef> = emptyList(),
    @SerialName("queue_item")
    val queueItem: QueueItem? = null,
    val warnings: List<String> = emptyList(),
)

@Serializable
data class WatchResultEntryJson(
    val profile: String,
    @SerialName("run_id")
    val runId: String,
    val status: RunStatus,
    @SerialName("exit_code")
    val exitCode: Int,
    @SerialName("duration_millis")
    val durationMillis: Long? = null,
    val downstream: List<DownstreamRunRef> = emptyList(),
    @SerialName("saved_to")
    val savedTo: String? = null,
    @SerialName("save_error")
    val saveError: String? = null,
    val error: String? = null,
    val warnings: List<String> = emptyList(),
)

@Serializable
data class RunWatchJson(
    @SerialName("schema_version")
    val schemaVersion: Int = JSON_SCHEMA_VERSION,
    val profile: String,
    @SerialName("exit_code")
    val exitCode: Int,
    val results: List<WatchResultEntryJson>,
    val warnings: List<String> = emptyList(),
)

@Serializable
data class RunParamsJson(
    @SerialName("schema_version")
    val schemaVersion: Int = JSON_SCHEMA_VERSION,
    val profile: String,
    @SerialName("run_id")
    val runId: String,
    val diff: Boolean,
    val parameters: Map<String, String?>,
    @SerialName("omitted_passwords")
    val omittedPasswords: List<String> = emptyList(),
)

@Spec("COMMANDS-13")
@Serializable
data class RunUrlJson(
    @SerialName("schema_version")
    val schemaVersion: Int = JSON_SCHEMA_VERSION,
    val profile: String,
    @SerialName("run_id")
    val runId: String,
    val url: String,
)

@Serializable
data class RunArtifactsJson(
    @SerialName("schema_version")
    val schemaVersion: Int = JSON_SCHEMA_VERSION,
    val profile: String,
    @SerialName("run_id")
    val runId: String,
    val artifacts: List<ArtifactInfo>,
)

@Serializable
data class DownloadedArtifactJson(
    @SerialName("relative_path")
    val relativePath: String,
    @SerialName("saved_to")
    val savedTo: String,
    val bytes: Long,
)

@Serializable
data class RunDownloadJson(
    @SerialName("schema_version")
    val schemaVersion: Int = JSON_SCHEMA_VERSION,
    val profile: String,
    @SerialName("run_id")
    val runId: String,
    val files: List<DownloadedArtifactJson>,
    @SerialName("skipped_artifacts")
    val skippedArtifacts: List<String> = emptyList(),
)

@Serializable
data class RunSaveJson(
    @SerialName("schema_version")
    val schemaVersion: Int = JSON_SCHEMA_VERSION,
    val profile: String,
    @SerialName("run_id")
    val runId: String,
    val directory: String,
    val status: RunStatus,
    val partial: Boolean,
    @SerialName("artifact_count")
    val artifactCount: Int,
    @SerialName("downstream_directories")
    val downstreamDirectories: List<String>,
    @SerialName("skipped_active_downstream")
    val skippedActiveDownstream: List<String> = emptyList(),
    @SerialName("skipped_artifacts")
    val skippedArtifacts: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
)

@Serializable
internal data class ParamsYamlAliasExport(
    val aliases: Map<String, Map<String, String>>,
)

@Spec("COMMANDS-11", "CLI-02")
@Serializable
data class StatusRunJson(
    @SerialName("run_id")
    val runId: String,
    val status: RunStatus,
    val stage: String? = null,
    @SerialName("elapsed_millis")
    val elapsedMillis: Long? = null,
    @SerialName("duration_millis")
    val durationMillis: Long? = null,
    @SerialName("age_millis")
    val ageMillis: Long? = null,
    val title: String? = null,
)

@Spec("COMMANDS-11", "CLI-02")
@Serializable
data class StatusSnapshotJson(
    @SerialName("schema_version")
    val schemaVersion: Int = JSON_SCHEMA_VERSION,
    val profile: String,
    val url: String,
    @SerialName("captured_at_millis")
    val capturedAtMillis: Long,
    val target: String? = null,
    val stale: Boolean = false,
    val error: String? = null,
    val active: List<StatusRunJson> = emptyList(),
    @SerialName("recent_failures")
    val recentFailures: List<StatusRunJson> = emptyList(),
    @SerialName("recent_runs")
    val recentRuns: List<StatusRunJson> = emptyList(),
    val warnings: List<String> = emptyList(),
)

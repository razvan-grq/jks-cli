package io.jnkscli.cli

import io.jnkscli.core.model.JSON_SCHEMA_VERSION
import io.jnkscli.core.model.RunStatus
import io.jnkscli.core.model.Spec
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Spec("TRIGGER-01", "CLI-02")
@Serializable
data class JobEntryJson(
    val alias: String,
    val path: String,
    @SerialName("repo_match")
    val repoMatch: String? = null,
    val triggerable: Boolean,
)

@Serializable
data class JobListJson(
    @SerialName("schema_version")
    val schemaVersion: Int = JSON_SCHEMA_VERSION,
    val profile: String,
    val jobs: List<JobEntryJson>,
)

@Serializable
data class JobParamEntryJson(
    val name: String,
    val type: String,
    @SerialName("default_value")
    val defaultValue: String? = null,
    val choices: List<String> = emptyList(),
    val description: String? = null,
    @SerialName("is_password")
    val isPassword: Boolean = false,
    @SerialName("param_aliases")
    val paramAliases: List<String> = emptyList(),
)

@Serializable
data class JobParamsJson(
    @SerialName("schema_version")
    val schemaVersion: Int = JSON_SCHEMA_VERSION,
    val profile: String,
    val job: String,
    @SerialName("jenkins_path")
    val jenkinsPath: String,
    val child: String? = null,
    val parameters: List<JobParamEntryJson>,
)

@Spec("TRIGGER-02", "CLI-02")
@Serializable
data class ParamAliasEntryJson(
    val job: String,
    @SerialName("short_name")
    val shortName: String,
    @SerialName("target_param")
    val targetParam: String,
    val source: String,
)

@Serializable
data class AliasBundleEntryJson(
    val name: String,
    val scope: String,
    val source: String,
    val parameters: Map<String, String>,
)

@Serializable
data class AliasListJson(
    @SerialName("schema_version")
    val schemaVersion: Int = JSON_SCHEMA_VERSION,
    val profile: String,
    val job: String? = null,
    @SerialName("param_aliases")
    val paramAliases: List<ParamAliasEntryJson>,
    val aliases: List<AliasBundleEntryJson>,
)

@Serializable
data class AliasShowJson(
    @SerialName("schema_version")
    val schemaVersion: Int = JSON_SCHEMA_VERSION,
    val profile: String,
    val job: String? = null,
    val name: String,
    val source: String,
    val parameters: Map<String, String>,
)

@Spec("TRIGGER-05", "TRIGGER-07", "CLI-02")
@Serializable
data class RunStartJson(
    @SerialName("schema_version")
    val schemaVersion: Int = JSON_SCHEMA_VERSION,
    val profile: String,
    val url: String,
    val job: String,
    @SerialName("jenkins_path")
    val jenkinsPath: String,
    val child: String? = null,
    @SerialName("change_request")
    val changeRequest: Boolean = false,
    @SerialName("source_branch")
    val sourceBranch: String? = null,
    @SerialName("dry_run")
    val dryRun: Boolean = false,
    @SerialName("run_id")
    val runId: String? = null,
    @SerialName("queue_id")
    val queueId: Long? = null,
    val number: Int? = null,
    val status: RunStatus? = null,
    val parameters: Map<String, String> = emptyMap(),
    val warnings: List<String> = emptyList(),
    @SerialName("watch_result")
    val watchResult: WatchResultEntryJson? = null,
    val error: String? = null,
)

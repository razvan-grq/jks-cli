package io.jnkscli.jenkins

import io.jnkscli.core.model.ParameterDefinition
import io.jnkscli.core.model.QueueItem
import io.jnkscli.core.model.RunSummary
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.TriggerResult
import io.jnkscli.core.model.WhoAmI
import java.io.OutputStream
import java.nio.file.Path

/**
 * Read-only Jenkins metadata and run inspection port (`COMMANDS-02`, `NAMING-02`, `TRIGGER-01`, `TRIGGER-04`).
 */
@Spec("COMMANDS-02", "NAMING-02", "TRIGGER-01", "TRIGGER-04")
interface JenkinsQueryApi {
    suspend fun whoAmI(): WhoAmI

    suspend fun getRun(
        jenkinsJobPath: String,
        child: String? = null,
        buildNumber: Int,
        profileName: String,
        jobDisplayName: String = jenkinsJobPath,
    ): RunDetails

    suspend fun getQueueItem(queueId: Long): QueueItem

    suspend fun getQueueItems(): List<QueueItem>

    suspend fun getJobParameterDefinitions(
        jenkinsJobPath: String,
        child: String? = null,
    ): List<ParameterDefinition>

    suspend fun getJobDetails(
        jenkinsJobPath: String,
        child: String? = null,
    ): JobInspection

    suspend fun listJobRuns(
        jenkinsJobPath: String,
        child: String? = null,
        limit: Int = 20,
        profileName: String,
        jobDisplayName: String = jenkinsJobPath,
    ): List<RunSummary>

    suspend fun getJobTree(
        jenkinsPath: String,
        buildsPerJob: Int = 10,
        profileName: String,
        jobAliasResolver: (String) -> String = { it },
    ): JobTreeItem

    suspend fun getWfApiDescribe(
        jenkinsJobPath: String,
        child: String? = null,
        buildNumber: Int,
    ): WfApiResult?

    suspend fun getTimestampedConsole(
        jenkinsJobPath: String,
        child: String? = null,
        buildNumber: Int,
    ): String?

    suspend fun getTestReport(
        jenkinsJobPath: String,
        child: String? = null,
        buildNumber: Int,
    ): TestReportResult?
}

/**
 * Mutating Jenkins build-trigger port (`TRIGGER-03`, `TRIGGER-05`).
 */
@Spec("TRIGGER-03", "TRIGGER-05")
interface JenkinsTriggerApi {
    suspend fun triggerBuild(
        jenkinsJobPath: String,
        child: String? = null,
        params: Map<String, String> = emptyMap(),
        hasParameterDefinitions: Boolean,
    ): TriggerResult
}

/**
 * Byte-exact console, artifact, and allowlisted raw API streaming port (`IO-01`, `API-01`).
 */
@Spec("IO-01", "API-01")
interface JenkinsStreamApi {
    suspend fun streamConsoleTo(
        jenkinsJobPath: String,
        child: String? = null,
        buildNumber: Int,
        output: OutputStream,
    ): Long

    suspend fun streamConsoleToFile(
        jenkinsJobPath: String,
        child: String? = null,
        buildNumber: Int,
        targetFile: Path,
        replaceExisting: Boolean = true,
    ): Long

    /** The console log as text, or `null` when it is longer than [maxBytes]; stops downloading at that point. */
    suspend fun getConsoleTextUpTo(
        jenkinsJobPath: String,
        child: String? = null,
        buildNumber: Int,
        maxBytes: Int,
    ): String?

    /** At most the last [maxBytes] of the console log, or `null` when this Jenkins cannot serve only the end of a log. */
    suspend fun getConsoleTail(
        jenkinsJobPath: String,
        child: String? = null,
        buildNumber: Int,
        maxBytes: Int,
    ): ConsoleTail?

    suspend fun downloadArtifact(
        jenkinsJobPath: String,
        child: String? = null,
        buildNumber: Int,
        artifactRelativePath: String,
        targetFile: Path,
        replaceExisting: Boolean = true,
    ): Long

    suspend fun streamRawApiGet(
        rawPath: String,
        queryParams: Map<String, String> = emptyMap(),
        configuredJobPaths: Collection<String>,
        allowUnrestrictedApi: Boolean,
        output: OutputStream,
    ): RawApiStreamResult

    suspend fun rawApiGetBytes(
        rawPath: String,
        queryParams: Map<String, String> = emptyMap(),
        configuredJobPaths: Collection<String>,
        allowUnrestrictedApi: Boolean,
    ): RawApiBytesResponse

    suspend fun rawApiGet(
        rawPath: String,
        queryParams: Map<String, String> = emptyMap(),
        configuredJobPaths: Collection<String>,
        allowUnrestrictedApi: Boolean,
    ): RawApiResponse
}

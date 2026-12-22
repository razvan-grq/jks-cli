package io.jnkscli.jenkins

import io.jnkscli.core.model.JenkinsJobPath
import io.jnkscli.core.model.SavedRunMetadata
import io.jnkscli.core.model.SavedRunSummary
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.nio.file.Path

data class BuildKey(
    val jobPath: JenkinsJobPath,
    val child: String?,
    val number: Int,
)

data class ArchiveTarget(
    val jenkinsJobPath: String,
    val child: String? = null,
    val buildNumber: Int,
    val profileName: String,
    val jobDisplayName: String = jenkinsJobPath,
) {
    internal fun identityKey(): BuildKey =
        BuildKey(JenkinsJobPath.of(jenkinsJobPath), child, buildNumber)
}

data class ArchiveResult(
    val directory: Path,
    val metadata: SavedRunMetadata,
    val summary: SavedRunSummary,
    val artifactCount: Int,
    val downstreamDirectories: List<Path>,
    val skippedActiveDownstream: List<String> = emptyList(),
    val skippedArtifacts: List<String> = emptyList(),
)

internal sealed interface ArtifactArchiveOutcome {
    data object Downloaded : ArtifactArchiveOutcome

    data class Skipped(
        val entry: String,
    ) : ArtifactArchiveOutcome
}

internal data class ArtifactsArchiveSummary(
    val downloadedCount: Int,
    val skippedEntries: List<String>,
)

internal sealed interface DownstreamArchiveOutcome {
    data object AlreadyVisited : DownstreamArchiveOutcome

    data class SkippedActive(
        val runId: String,
    ) : DownstreamArchiveOutcome

    data class Archived(
        val directory: Path,
        val runId: String,
    ) : DownstreamArchiveOutcome
}

internal data class DownstreamArchiveSummary(
    val directories: List<Path>,
    val runIds: List<String>,
    val skippedActiveRunIds: List<String>,
)

/** `IO-04` in-progress marker (`.jnks-incomplete.json`) payload; `schema_version` is required. */
@Serializable
internal data class ArchiveInProgressMarker(
    @SerialName("schema_version")
    val schemaVersion: Int,
    @SerialName("run_id")
    val runId: String,
)

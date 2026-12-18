package io.jkscli.jenkins

import io.jkscli.core.io.FileIo
import io.jkscli.core.model.NodeWaitAnalysis
import io.jkscli.core.model.SavedRunMetadata
import io.jkscli.core.model.SavedRunSummary
import io.jkscli.core.model.Spec
import io.jkscli.core.model.TimestampWaitParser
import java.nio.file.Path

/**
 * Resolves executor/node wait metrics and constructs `summary.json` and `metadata.json` payloads
 * for archived Jenkins runs (`COMMANDS-05`, `IO-04`, `IO-05`).
 */
@Spec("COMMANDS-05", "IO-04", "IO-05")
internal object ArchivePayloadBuilder {
    suspend fun resolveNodeWait(
        queries: JenkinsQueryApi,
        target: ArchiveTarget,
        consoleFile: Path,
    ): NodeWaitAnalysis {
        val rawWait = TimestampWaitParser.parse(FileIo.readUtf8(consoleFile))
        if (rawWait.hasTimestamps) return rawWait
        val timestampedConsole =
            queries.getTimestampedConsole(
                jenkinsJobPath = target.jenkinsJobPath,
                child = target.child,
                buildNumber = target.buildNumber,
            )
        return if (!timestampedConsole.isNullOrBlank()) {
            TimestampWaitParser.parse(timestampedConsole)
        } else {
            rawWait
        }
    }

    fun buildSummary(
        target: ArchiveTarget,
        runDetails: RunDetails,
        wfApi: WfApiResult?,
        waitAnalysis: NodeWaitAnalysis,
        testReport: TestReportResult?,
    ): SavedRunSummary {
        val stagesWithWait =
            wfApi?.stages.orEmpty().map { stage ->
                stage.copy(nodeWaitMillis = waitAnalysis.stageWaitMillis[stage.name])
            }
        return SavedRunSummary(
            profile = target.profileName,
            runId = runDetails.summary.runId,
            status = runDetails.summary.status,
            durationMillis = runDetails.summary.durationMillis ?: 0L,
            totalNodeWaitMillis = waitAnalysis.totalWaitMillis,
            unscopedNodeWaitMillis = waitAnalysis.unscopedWaitMillis,
            stages = stagesWithWait,
            testReport = testReport?.summary,
        )
    }

    fun buildMetadata(
        target: ArchiveTarget,
        runDetails: RunDetails,
        partial: Boolean,
        downstreamRunIds: List<String>,
        skippedArtifacts: List<String>,
    ): SavedRunMetadata {
        val safeParameters =
            buildMap {
                for (param in runDetails.parameters) {
                    if (!param.isPassword) {
                        put(param.name, param.value)
                    }
                }
            }
        return SavedRunMetadata(
            profile = target.profileName,
            runId = runDetails.summary.runId,
            url = runDetails.summary.url ?: "",
            status = runDetails.summary.status,
            timestampMillis = runDetails.summary.timestampMillis ?: 0L,
            durationMillis = runDetails.summary.durationMillis ?: 0L,
            partial = partial && runDetails.summary.status.isActive,
            parameters = safeParameters,
            causes = runDetails.summary.causes,
            downstreamRunIds = downstreamRunIds,
            skippedArtifacts = skippedArtifacts,
        )
    }
}

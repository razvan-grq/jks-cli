package io.jkscli.jenkins

import io.jkscli.core.io.AtomicFileWriter
import io.jkscli.core.io.JsonCodec
import io.jkscli.core.io.SafePathResolver
import io.jkscli.core.model.SavedRunMetadata
import io.jkscli.core.model.SavedRunSummary
import io.jkscli.core.model.Slugger
import io.jkscli.core.model.TimestampWaitParser
import io.jkscli.core.model.UsageException
import java.nio.file.Files
import java.nio.file.Path

data class ArchiveTarget(
    val jenkinsJobPath: String,
    val child: String? = null,
    val buildNumber: Int,
    val profileName: String,
    val jobDisplayName: String = jenkinsJobPath,
)

data class ArchiveResult(
    val directory: Path,
    val metadata: SavedRunMetadata,
    val summary: SavedRunSummary,
    val artifactCount: Int,
    val downstreamDirectories: List<Path>,
)

/**
 * Archives a Jenkins run (and optional downstream runs) into the deterministic, Windows-safe
 * layout specified by SPEC Section 9 (R12, R13, R20).
 */
class RunArchiver(
    private val client: JenkinsClient,
) {
    suspend fun save(
        target: ArchiveTarget,
        targetDir: Path,
        partial: Boolean = false,
        downstreamTargets: List<ArchiveTarget> = emptyList(),
    ): ArchiveResult {
        val visited = LinkedHashSet<Triple<String, String?, Int>>()
        return saveInternal(
            target = target,
            targetDir = targetDir.toAbsolutePath().normalize(),
            partial = partial,
            downstreamTargets = downstreamTargets,
            visited = visited,
        )
    }

    private suspend fun saveInternal(
        target: ArchiveTarget,
        targetDir: Path,
        partial: Boolean,
        downstreamTargets: List<ArchiveTarget>,
        visited: MutableSet<Triple<String, String?, Int>>,
    ): ArchiveResult {
        val visitKey = Triple(target.jenkinsJobPath, target.child, target.buildNumber)
        visited.add(visitKey)

        val runDetails =
            client.getRun(
                jenkinsJobPath = target.jenkinsJobPath,
                child = target.child,
                buildNumber = target.buildNumber,
                profileName = target.profileName,
                jobDisplayName = target.jobDisplayName,
            )

        if (runDetails.summary.status.isActive && !partial) {
            throw UsageException(
                "Run '${runDetails.summary.runId}' is still ${runDetails.summary.status.wireName}. " +
                    "Wait for completion or pass --partial to archive an in-progress run.",
            )
        }

        Files.createDirectories(targetDir)

        // 1. Raw consoleText (byte-for-byte, R7)
        val consoleText =
            client.getConsoleText(
                jenkinsJobPath = target.jenkinsJobPath,
                child = target.child,
                buildNumber = target.buildNumber,
            )
        AtomicFileWriter.writeUtf8(targetDir.resolve("console.txt"), consoleText)

        // 2. Raw wfapi/describe (present if plugin installed, R8)
        val wfApi =
            client.getWfApiDescribe(
                jenkinsJobPath = target.jenkinsJobPath,
                child = target.child,
                buildNumber = target.buildNumber,
            )
        if (wfApi != null) {
            AtomicFileWriter.writeUtf8(targetDir.resolve("wfapi.json"), wfApi.rawJson)
        }

        // 3. Node wait analysis (R9, S6): parse console.txt first (handles global bracketed Timestamper
        // without an extra HTTP call), falling back to `/timestamps/?time=...&appendLog` when absent.
        val rawWaitAnalysis = TimestampWaitParser.parse(consoleText)
        val waitAnalysis =
            if (rawWaitAnalysis.hasTimestamps) {
                rawWaitAnalysis
            } else {
                val timestampedConsole =
                    client.getTimestampedConsole(
                        jenkinsJobPath = target.jenkinsJobPath,
                        child = target.child,
                        buildNumber = target.buildNumber,
                    )
                if (!timestampedConsole.isNullOrBlank()) {
                    TimestampWaitParser.parse(timestampedConsole)
                } else {
                    rawWaitAnalysis
                }
            }

        // 4. Raw testReport/api/json (present if available, R11)
        val testReport =
            client.getTestReport(
                jenkinsJobPath = target.jenkinsJobPath,
                child = target.child,
                buildNumber = target.buildNumber,
            )
        if (testReport != null) {
            AtomicFileWriter.writeUtf8(targetDir.resolve("test-report.json"), testReport.rawJson)
        }

        // 5. Archived artifacts (path-traversal validated via SafePathResolver, R10)
        val artifactsDir = targetDir.resolve("artifacts")
        if (runDetails.artifacts.isNotEmpty()) {
            Files.createDirectories(artifactsDir)
        }
        var downloadedArtifacts = 0
        for (artifact in runDetails.artifacts) {
            val dest = SafePathResolver.resolveWithin(artifactsDir, artifact.relativePath)
            client.downloadArtifact(
                jenkinsJobPath = target.jenkinsJobPath,
                child = target.child,
                buildNumber = target.buildNumber,
                artifactRelativePath = artifact.relativePath,
                targetFile = dest,
            )
            downloadedArtifacts++
        }

        // 6. Downstream runs under `downstream/<job-slug>-<number>/`
        val downstreamDirs = mutableListOf<Path>()
        val downstreamRunIds = mutableListOf<String>()
        for (downstream in downstreamTargets) {
            val downstreamKey = Triple(downstream.jenkinsJobPath, downstream.child, downstream.buildNumber)
            if (downstreamKey in visited) continue

            val dirName =
                Slugger.runDirectoryName(
                    jobAliasOrPath = downstream.jobDisplayName,
                    child = downstream.child,
                    number = downstream.buildNumber,
                )
            val downstreamDir = targetDir.resolve("downstream").resolve(dirName)
            val downstreamResult =
                saveInternal(
                    target = downstream,
                    targetDir = downstreamDir,
                    partial = partial,
                    downstreamTargets = emptyList(),
                    visited = visited,
                )
            downstreamDirs.add(downstreamDir)
            downstreamRunIds.add(downstreamResult.metadata.runId)
        }

        // 7. Derived `summary.json` and `metadata.json` (omitting PasswordParameterValue, R27)
        val stagesWithWait =
            wfApi?.stages.orEmpty().map { stage ->
                stage.copy(nodeWaitMillis = waitAnalysis.stageWaitMillis[stage.name])
            }

        val safeParameters = LinkedHashMap<String, String?>()
        for (param in runDetails.parameters) {
            if (!param.isPassword) {
                safeParameters[param.name] = param.value
            }
        }

        val metadata =
            SavedRunMetadata(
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
            )
        AtomicFileWriter.writeUtf8(
            targetDir.resolve("metadata.json"),
            JsonCodec.encode(SavedRunMetadata.serializer(), metadata, pretty = true),
        )

        val summary =
            SavedRunSummary(
                profile = target.profileName,
                runId = runDetails.summary.runId,
                status = runDetails.summary.status,
                durationMillis = runDetails.summary.durationMillis ?: 0L,
                totalNodeWaitMillis = waitAnalysis.totalWaitMillis,
                unscopedNodeWaitMillis = waitAnalysis.unscopedWaitMillis,
                stages = stagesWithWait,
                testReport = testReport?.summary,
            )
        AtomicFileWriter.writeUtf8(
            targetDir.resolve("summary.json"),
            JsonCodec.encode(SavedRunSummary.serializer(), summary, pretty = true),
        )

        return ArchiveResult(
            directory = targetDir,
            metadata = metadata,
            summary = summary,
            artifactCount = downloadedArtifacts,
            downstreamDirectories = downstreamDirs,
        )
    }
}

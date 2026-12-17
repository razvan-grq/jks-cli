package io.jkscli.jenkins

import io.jkscli.core.io.AtomicFileWriter
import io.jkscli.core.io.FileIo
import io.jkscli.core.io.JsonCodec
import io.jkscli.core.io.SafePathResolver
import io.jkscli.core.model.ArtifactInfo
import io.jkscli.core.model.NodeWaitAnalysis
import io.jkscli.core.model.SavedRunMetadata
import io.jkscli.core.model.SavedRunSummary
import io.jkscli.core.model.Slugger
import io.jkscli.core.model.Spec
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
    val skippedActiveDownstream: List<String> = emptyList(),
    val skippedArtifacts: List<String> = emptyList(),
)

/**
 * Archives a Jenkins run (and optional downstream runs) into the deterministic layout specified by
 * `IO-04`, `IO-01`, `IO-02`, `IO-03`, `IO-05`, and `NAMING-03`.
 */
@Spec("IO-04", "IO-01", "IO-02", "IO-03", "IO-05", "NAMING-03")
class RunArchiver(
    private val client: JenkinsClient,
) {
    suspend fun save(
        target: ArchiveTarget,
        targetDir: Path,
        partial: Boolean = false,
        downstreamTargets: List<ArchiveTarget> = emptyList(),
        windowsSafe: Boolean = SafePathResolver.isWindowsHost(),
    ): ArchiveResult {
        val visited = LinkedHashSet<Triple<String, String?, Int>>()
        return saveInternal(
            target = target,
            targetDir = targetDir.toAbsolutePath().normalize(),
            partial = partial,
            downstreamTargets = downstreamTargets,
            windowsSafe = windowsSafe,
            visited = visited,
        )
    }

    private suspend fun saveInternal(
        target: ArchiveTarget,
        targetDir: Path,
        partial: Boolean,
        downstreamTargets: List<ArchiveTarget>,
        windowsSafe: Boolean,
        visited: MutableSet<Triple<String, String?, Int>>,
    ): ArchiveResult {
        visited.add(Triple(target.jenkinsJobPath, target.child, target.buildNumber))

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

        // IO-04: refuse non-empty foreign directories, never follow symlinks, and remove any prior
        // `metadata.json` FIRST on re-save so a failed second save never looks complete.
        prepareArchiveDirectory(targetDir, runDetails.summary.runId)

        // IO-01: stream raw consoleText bytes directly to disk (byte-for-byte, constant memory).
        val consoleFile = targetDir.resolve("console.txt")
        client.streamConsoleToFile(
            jenkinsJobPath = target.jenkinsJobPath,
            child = target.child,
            buildNumber = target.buildNumber,
            targetFile = consoleFile,
            replaceExisting = true,
        )

        // COMMANDS-04: raw wfapi/describe (present if plugin installed).
        val wfApi =
            client.getWfApiDescribe(
                jenkinsJobPath = target.jenkinsJobPath,
                child = target.child,
                buildNumber = target.buildNumber,
            )
        if (wfApi != null) {
            AtomicFileWriter.writeUtf8(targetDir.resolve("wfapi.json"), wfApi.rawJson)
        }

        // COMMANDS-05: parse console.txt timestamps first, fall back to /timestamps/ when absent.
        val waitAnalysis = resolveNodeWait(target, consoleFile)

        // COMMANDS-04: raw testReport/api/json (present if available).
        val testReport =
            client.getTestReport(
                jenkinsJobPath = target.jenkinsJobPath,
                child = target.child,
                buildNumber = target.buildNumber,
            )
        if (testReport != null) {
            AtomicFileWriter.writeUtf8(targetDir.resolve("test-report.json"), testReport.rawJson)
        }

        // IO-02: archive valid artifacts; skip unsafe paths with warning + metadata record instead of aborting.
        val (downloadedArtifacts, skippedArtifacts) =
            archiveArtifacts(target, targetDir, runDetails.artifacts, windowsSafe)

        // IO-04: archive downstream runs (skip active detached downstream without failing parent save).
        val (downstreamDirs, downstreamRunIds, skippedActive) =
            archiveDownstreamRuns(targetDir, partial, downstreamTargets, windowsSafe, visited)

        // IO-04: write `summary.json`, then `metadata.json` LAST as the completion commit marker.
        val summary = buildSummary(target, runDetails, wfApi, waitAnalysis, testReport)
        AtomicFileWriter.writeUtf8(
            targetDir.resolve("summary.json"),
            JsonCodec.encode(SavedRunSummary.serializer(), summary, pretty = true),
        )

        val metadata = buildMetadata(target, runDetails, partial, downstreamRunIds, skippedArtifacts)
        AtomicFileWriter.writeUtf8(
            targetDir.resolve("metadata.json"),
            JsonCodec.encode(SavedRunMetadata.serializer(), metadata, pretty = true),
        )

        return ArchiveResult(
            directory = targetDir,
            metadata = metadata,
            summary = summary,
            artifactCount = downloadedArtifacts,
            downstreamDirectories = downstreamDirs,
            skippedActiveDownstream = skippedActive,
            skippedArtifacts = skippedArtifacts,
        )
    }

    private suspend fun resolveNodeWait(
        target: ArchiveTarget,
        consoleFile: Path,
    ): NodeWaitAnalysis {
        val rawWait = TimestampWaitParser.parse(FileIo.readUtf8(consoleFile))
        if (rawWait.hasTimestamps) return rawWait
        val timestampedConsole =
            client.getTimestampedConsole(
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

    private suspend fun archiveArtifacts(
        target: ArchiveTarget,
        targetDir: Path,
        artifacts: List<ArtifactInfo>,
        windowsSafe: Boolean,
    ): Pair<Int, List<String>> {
        val artifactsDir = targetDir.resolve("artifacts")
        var downloaded = 0
        val skipped = mutableListOf<String>()

        for (artifact in artifacts) {
            val dest =
                try {
                    SafePathResolver.resolveWithin(artifactsDir, artifact.relativePath, windowsSafe = windowsSafe)
                } catch (e: UsageException) {
                    skipped.add("${artifact.relativePath} (${e.message})")
                    continue
                }
            if (downloaded == 0) {
                Files.createDirectories(artifactsDir)
            }
            client.downloadArtifact(
                jenkinsJobPath = target.jenkinsJobPath,
                child = target.child,
                buildNumber = target.buildNumber,
                artifactRelativePath = artifact.relativePath,
                targetFile = dest,
                replaceExisting = true,
            )
            downloaded += 1
        }
        return downloaded to skipped
    }

    private suspend fun archiveDownstreamRuns(
        targetDir: Path,
        partial: Boolean,
        downstreamTargets: List<ArchiveTarget>,
        windowsSafe: Boolean,
        visited: MutableSet<Triple<String, String?, Int>>,
    ): Triple<List<Path>, List<String>, List<String>> {
        val downstreamDirs = mutableListOf<Path>()
        val downstreamRunIds = mutableListOf<String>()
        val skippedActive = mutableListOf<String>()

        for (downstream in downstreamTargets) {
            val key = Triple(downstream.jenkinsJobPath, downstream.child, downstream.buildNumber)
            if (key in visited) continue

            val downstreamDetails =
                client.getRun(
                    jenkinsJobPath = downstream.jenkinsJobPath,
                    child = downstream.child,
                    buildNumber = downstream.buildNumber,
                    profileName = downstream.profileName,
                    jobDisplayName = downstream.jobDisplayName,
                )
            downstreamRunIds.add(downstreamDetails.summary.runId)

            if (downstreamDetails.summary.status.isActive && !partial) {
                skippedActive.add(downstreamDetails.summary.runId)
                continue
            }

            val dirName =
                Slugger.runDirectoryName(
                    jobAliasOrPath = downstream.jobDisplayName,
                    child = downstream.child,
                    number = downstream.buildNumber,
                )
            val downstreamDir = targetDir.resolve("downstream").resolve(dirName)
            val result =
                saveInternal(
                    target = downstream,
                    targetDir = downstreamDir,
                    partial = partial,
                    downstreamTargets = emptyList(),
                    windowsSafe = windowsSafe,
                    visited = visited,
                )
            downstreamDirs.add(result.directory)
        }
        return Triple(downstreamDirs, downstreamRunIds, skippedActive)
    }

    private fun buildSummary(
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

    private fun buildMetadata(
        target: ArchiveTarget,
        runDetails: RunDetails,
        partial: Boolean,
        downstreamRunIds: List<String>,
        skippedArtifacts: List<String>,
    ): SavedRunMetadata {
        val safeParameters = LinkedHashMap<String, String?>()
        for (param in runDetails.parameters) {
            if (!param.isPassword) {
                safeParameters[param.name] = param.value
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

    private fun prepareArchiveDirectory(
        targetDir: Path,
        expectedRunId: String,
    ) {
        if (Files.isSymbolicLink(targetDir)) {
            throw UsageException("Refusing symbolic link target directory '$targetDir' (IO-04)")
        }
        if (!Files.exists(targetDir)) {
            Files.createDirectories(targetDir)
            return
        }
        if (!Files.isDirectory(targetDir)) {
            throw UsageException("Target path '$targetDir' exists and is not a directory (IO-04)")
        }

        val existingMetaFile = targetDir.resolve("metadata.json")
        if (Files.isSymbolicLink(existingMetaFile)) {
            throw UsageException("Refusing symbolic link 'metadata.json' in '$targetDir' (IO-04)")
        }

        if (!Files.exists(existingMetaFile)) {
            val isNonEmpty = Files.list(targetDir).use { it.findFirst().isPresent }
            if (isNonEmpty) {
                throw UsageException(
                    "Target directory '$targetDir' is not empty and does not hold a jks archive for '$expectedRunId'. " +
                        "Choose a fresh or empty directory (IO-04).",
                )
            }
            return
        }

        val existing =
            try {
                JsonCodec.decode(SavedRunMetadata.serializer(), FileIo.readUtf8(existingMetaFile))
            } catch (_: Exception) {
                throw UsageException(
                    "Target directory '$targetDir' contains an unreadable 'metadata.json'. Choose a fresh directory (IO-04).",
                )
            }
        if (existing.runId != expectedRunId) {
            throw UsageException(
                "Target directory '$targetDir' already holds saved run '${existing.runId}'; " +
                    "refusing to mix with '$expectedRunId'. Choose a different target directory (IO-04).",
            )
        }

        // IO-04: remove previous completion marker FIRST so a failed re-save never appears complete.
        Files.deleteIfExists(existingMetaFile)
        cleanStaleOptionalFilesNoFollow(targetDir)
    }

    private fun cleanStaleOptionalFilesNoFollow(targetDir: Path) {
        deleteNoFollow(targetDir.resolve("wfapi.json"))
        deleteNoFollow(targetDir.resolve("test-report.json"))
        deleteNoFollow(targetDir.resolve("artifacts"))
    }

    private fun deleteNoFollow(path: Path) {
        if (Files.isSymbolicLink(path)) {
            Files.deleteIfExists(path)
            return
        }
        if (!Files.exists(path)) return
        if (Files.isDirectory(path)) {
            Files.list(path).use { children ->
                children.forEach { child -> deleteNoFollow(child) }
            }
        }
        Files.deleteIfExists(path)
    }
}

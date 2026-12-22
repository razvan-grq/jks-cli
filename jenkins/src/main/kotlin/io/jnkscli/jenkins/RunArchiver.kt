package io.jnkscli.jenkins

import io.jnkscli.core.io.AtomicFileWriter
import io.jnkscli.core.io.JsonCodec
import io.jnkscli.core.io.SafePathResolver
import io.jnkscli.core.model.ArtifactInfo
import io.jnkscli.core.model.RuntimeJnksException
import io.jnkscli.core.model.SavedRunMetadata
import io.jnkscli.core.model.SavedRunSummary
import io.jnkscli.core.model.Slugger
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.UsageException
import io.jnkscli.core.model.requireUsage
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.isSymbolicLink

private data class ArchiveOptions(
    val partial: Boolean,
    val windowsSafe: Boolean,
)

/**
 * Archives a Jenkins run (and optional downstream runs) into the deterministic layout specified by
 * `IO-04`, `IO-01`, `IO-02`, `IO-03`, `IO-05`, and `NAMING-03`.
 */
@Spec("IO-04", "IO-01", "IO-02", "IO-03", "IO-05", "NAMING-03")
class RunArchiver internal constructor(
    private val queries: JenkinsQueryApi,
    private val streams: JenkinsStreamApi,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    constructor(
        client: JenkinsClient,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(
        queries = client,
        streams = client,
        ioDispatcher = ioDispatcher,
    )

    /**
     * Saves [target] (and [downstreamTargets]) into [targetDir], recording [warnings] in its `metadata.json`.
     *
     * Throws [UsageException] (exit `10`) when the target is refused (symlink, not a directory, foreign
     * non-empty folder, active run without [partial]) and [RuntimeJnksException] (exit `15`) for HTTP and
     * filesystem failures; raw [IOException]s never escape.
     */
    suspend fun save(
        target: ArchiveTarget,
        targetDir: Path,
        partial: Boolean = false,
        downstreamTargets: List<ArchiveTarget> = emptyList(),
        windowsSafe: Boolean = SafePathResolver.isWindowsHost(),
        warnings: List<String> = emptyList(),
    ): ArchiveResult {
        val normalizedDir = targetDir.toAbsolutePath().normalize()
        val options = ArchiveOptions(partial = partial, windowsSafe = windowsSafe)
        val visited = LinkedHashSet<BuildKey>()
        // IO-04: filesystem errors (permission denied, disk full, ...) surface as exit-15 errors naming the path.
        return ArchiveTargetGuard.withFilesystemErrorsWrapped(normalizedDir) {
            saveInternal(
                target = target,
                targetDir = normalizedDir,
                downstreamTargets = downstreamTargets,
                options = options,
                visited = visited,
                warnings = warnings,
            )
        }
    }

    private suspend fun saveInternal(
        target: ArchiveTarget,
        targetDir: Path,
        downstreamTargets: List<ArchiveTarget>,
        options: ArchiveOptions,
        visited: MutableSet<BuildKey>,
        warnings: List<String> = emptyList(),
    ): ArchiveResult {
        visited.add(target.identityKey())

        val runDetails = fetchRunDetails(target)
        requireUsage(!runDetails.summary.status.isActive || options.partial) {
            "Run '${runDetails.summary.runId}' is still ${runDetails.summary.status.wireName}. " +
                "Wait for completion or pass --partial to archive an in-progress run."
        }

        // IO-04: refuse foreign targets, write the in-progress marker FIRST, then remove any prior
        // `metadata.json` on re-save so a failed save never looks complete but stays resumable.
        ArchiveTargetGuard.prepareArchiveDirectory(targetDir, runDetails.summary.runId)

        // IO-01: stream raw consoleText bytes directly to disk (byte-for-byte, constant memory).
        val consoleFile = targetDir.resolve("console.txt")
        streams.streamConsoleToFile(
            jenkinsJobPath = target.jenkinsJobPath,
            child = target.child,
            buildNumber = target.buildNumber,
            targetFile = consoleFile,
            replaceExisting = true,
        )

        // COMMANDS-04 & COMMANDS-05: optional stage describe, node wait analysis, and JUnit test report.
        val wfApi = saveOptionalWfApi(target, targetDir)
        val waitAnalysis = ArchivePayloadBuilder.resolveNodeWait(queries, target, consoleFile)
        val testReport = saveOptionalTestReport(target, targetDir)

        // IO-02: archive valid artifacts; skip unsafe paths with warning + metadata record instead of aborting.
        val artifacts = archiveArtifacts(target, targetDir, runDetails.artifacts, options.windowsSafe)

        // IO-04: archive downstream runs (skip active detached downstream without failing parent save).
        val downstream = archiveDownstreamRuns(targetDir, downstreamTargets, options, visited)

        // IO-04: write `summary.json`, then `metadata.json` LAST as the completion commit marker.
        val summary = ArchivePayloadBuilder.buildSummary(target, runDetails, wfApi, waitAnalysis, testReport)
        val metadata =
            ArchivePayloadBuilder.buildMetadata(
                target = target,
                runDetails = runDetails,
                partial = options.partial,
                downstreamRunIds = downstream.runIds,
                skippedArtifacts = artifacts.skippedEntries,
                warnings = warnings,
            )
        commitArchiveFiles(targetDir, summary, metadata)

        return ArchiveResult(
            directory = targetDir,
            metadata = metadata,
            summary = summary,
            artifactCount = artifacts.downloadedCount,
            downstreamDirectories = downstream.directories,
            skippedActiveDownstream = downstream.skippedActiveRunIds,
            skippedArtifacts = artifacts.skippedEntries,
        )
    }

    private suspend fun fetchRunDetails(target: ArchiveTarget): RunDetails =
        queries.getRun(
            jenkinsJobPath = target.jenkinsJobPath,
            child = target.child,
            buildNumber = target.buildNumber,
            profileName = target.profileName,
            jobDisplayName = target.jobDisplayName,
        )

    private suspend fun saveOptionalWfApi(
        target: ArchiveTarget,
        targetDir: Path,
    ): WfApiResult? {
        val wfApi = queries.getWfApiDescribe(target.jenkinsJobPath, target.child, target.buildNumber)
        if (wfApi != null) {
            AtomicFileWriter.writeUtf8(targetDir.resolve("wfapi.json"), wfApi.rawJson)
        }
        return wfApi
    }

    private suspend fun saveOptionalTestReport(
        target: ArchiveTarget,
        targetDir: Path,
    ): TestReportResult? {
        val testReport = queries.getTestReport(target.jenkinsJobPath, target.child, target.buildNumber)
        if (testReport != null) {
            AtomicFileWriter.writeUtf8(targetDir.resolve("test-report.json"), testReport.rawJson)
        }
        return testReport
    }

    private suspend fun commitArchiveFiles(
        targetDir: Path,
        summary: SavedRunSummary,
        metadata: SavedRunMetadata,
    ) {
        AtomicFileWriter.writeUtf8(
            targetDir.resolve("summary.json"),
            JsonCodec.encode(SavedRunSummary.serializer(), summary, pretty = true),
        )
        AtomicFileWriter.writeUtf8(
            targetDir.resolve(ArchiveTargetGuard.METADATA_FILE),
            JsonCodec.encode(SavedRunMetadata.serializer(), metadata, pretty = true),
        )
        // IO-04: the archive is committed; only now drop the in-progress marker.
        withContext(ioDispatcher) {
            targetDir.resolve(ArchiveTargetGuard.IN_PROGRESS_MARKER).deleteIfExists()
        }
    }

    private suspend fun archiveArtifacts(
        target: ArchiveTarget,
        targetDir: Path,
        artifacts: List<ArtifactInfo>,
        windowsSafe: Boolean,
    ): ArtifactsArchiveSummary {
        val artifactsDir = targetDir.resolve("artifacts")
        var dirCreated = false
        val outcomes =
            artifacts.map { artifact ->
                val outcome = archiveSingleArtifact(target, artifactsDir, artifact, windowsSafe, dirCreated)
                if (outcome is ArtifactArchiveOutcome.Downloaded) {
                    dirCreated = true
                }
                outcome
            }
        return ArtifactsArchiveSummary(
            downloadedCount = outcomes.count { it is ArtifactArchiveOutcome.Downloaded },
            skippedEntries = outcomes.filterIsInstance<ArtifactArchiveOutcome.Skipped>().map(ArtifactArchiveOutcome.Skipped::entry),
        )
    }

    private suspend fun archiveSingleArtifact(
        target: ArchiveTarget,
        artifactsDir: Path,
        artifact: ArtifactInfo,
        windowsSafe: Boolean,
        dirCreated: Boolean,
    ): ArtifactArchiveOutcome {
        val dest =
            try {
                SafePathResolver.resolveWithin(artifactsDir, artifact.relativePath, windowsSafe = windowsSafe)
            } catch (e: UsageException) {
                return ArtifactArchiveOutcome.Skipped("${artifact.relativePath} (${e.message})")
            }
        if (!dirCreated) {
            withContext(ioDispatcher) {
                artifactsDir.createDirectories()
            }
        }
        streams.downloadArtifact(
            jenkinsJobPath = target.jenkinsJobPath,
            child = target.child,
            buildNumber = target.buildNumber,
            artifactRelativePath = artifact.relativePath,
            targetFile = dest,
            replaceExisting = true,
        )
        return ArtifactArchiveOutcome.Downloaded
    }

    private suspend fun archiveDownstreamRuns(
        targetDir: Path,
        downstreamTargets: List<ArchiveTarget>,
        options: ArchiveOptions,
        visited: MutableSet<BuildKey>,
    ): DownstreamArchiveSummary {
        val outcomes =
            downstreamTargets.map { downstream ->
                archiveSingleDownstream(targetDir, downstream, options, visited)
            }
        val archived = outcomes.filterIsInstance<DownstreamArchiveOutcome.Archived>()
        val skipped = outcomes.filterIsInstance<DownstreamArchiveOutcome.SkippedActive>()
        return DownstreamArchiveSummary(
            directories = archived.map(DownstreamArchiveOutcome.Archived::directory),
            runIds =
                outcomes.mapNotNull { outcome ->
                    when (outcome) {
                        is DownstreamArchiveOutcome.Archived -> outcome.runId
                        is DownstreamArchiveOutcome.SkippedActive -> outcome.runId
                        DownstreamArchiveOutcome.AlreadyVisited -> null
                    }
                },
            skippedActiveRunIds = skipped.map(DownstreamArchiveOutcome.SkippedActive::runId),
        )
    }

    private suspend fun archiveSingleDownstream(
        targetDir: Path,
        downstream: ArchiveTarget,
        options: ArchiveOptions,
        visited: MutableSet<BuildKey>,
    ): DownstreamArchiveOutcome {
        if (downstream.identityKey() in visited) {
            return DownstreamArchiveOutcome.AlreadyVisited
        }
        val downstreamDetails = fetchRunDetails(downstream)
        val runId = downstreamDetails.summary.runId
        if (downstreamDetails.summary.status.isActive && !options.partial) {
            return DownstreamArchiveOutcome.SkippedActive(runId)
        }
        val dirName =
            Slugger.runDirectoryName(
                jobAliasOrPath = downstream.jobDisplayName,
                child = downstream.child,
                number = downstream.buildNumber,
            )
        val downstreamRoot = targetDir.resolve("downstream")
        requireUsage(!downstreamRoot.isSymbolicLink()) {
            "Refusing symbolic link at downstream directory '$downstreamRoot'"
        }
        val downstreamDir = downstreamRoot.resolve(dirName)
        val result =
            saveInternal(
                target = downstream,
                targetDir = downstreamDir,
                downstreamTargets = emptyList(),
                options = options,
                visited = visited,
            )
        return DownstreamArchiveOutcome.Archived(result.directory, runId)
    }

    companion object {
        /** IO-04: in-progress marker written first by every save and removed after `metadata.json`. */
        const val IN_PROGRESS_MARKER: String = ArchiveTargetGuard.IN_PROGRESS_MARKER

        @Spec("IO-04")
        fun checkSaveTarget(
            targetDir: Path,
            expectedRunId: String?,
        ) = ArchiveTargetGuard.checkSaveTarget(targetDir, expectedRunId)

        @Spec("IO-04")
        fun validateSaveRoot(saveRoot: Path) = ArchiveTargetGuard.validateSaveRoot(saveRoot)

        /** Canonical run ID that [RunArchiver.save] records in `metadata.json` and the marker for [target]. */
        @Spec("IO-04")
        fun expectedRunId(target: ArchiveTarget): String = ArchiveTargetGuard.expectedRunId(target)
    }
}

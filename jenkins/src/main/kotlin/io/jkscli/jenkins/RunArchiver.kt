package io.jkscli.jenkins

import io.jkscli.core.io.AtomicFileWriter
import io.jkscli.core.io.FileIo
import io.jkscli.core.io.JsonCodec
import io.jkscli.core.io.SafePathResolver
import io.jkscli.core.model.ArtifactInfo
import io.jkscli.core.model.JSON_SCHEMA_VERSION
import io.jkscli.core.model.NodeWaitAnalysis
import io.jkscli.core.model.RunId
import io.jkscli.core.model.RunRef
import io.jkscli.core.model.RuntimeJksException
import io.jkscli.core.model.SavedRunMetadata
import io.jkscli.core.model.SavedRunSummary
import io.jkscli.core.model.Slugger
import io.jkscli.core.model.Spec
import io.jkscli.core.model.TimestampWaitParser
import io.jkscli.core.model.UsageException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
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
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    /**
     * Saves [target] (and [downstreamTargets]) into [targetDir].
     *
     * Throws [UsageException] (exit `10`) when the target is refused (symlink, not a directory, foreign
     * non-empty folder, active run without [partial]) and [RuntimeJksException] (exit `15`) for HTTP and
     * filesystem failures; raw [IOException]s never escape.
     */
    suspend fun save(
        target: ArchiveTarget,
        targetDir: Path,
        partial: Boolean = false,
        downstreamTargets: List<ArchiveTarget> = emptyList(),
        windowsSafe: Boolean = SafePathResolver.isWindowsHost(),
    ): ArchiveResult {
        val normalizedDir = targetDir.toAbsolutePath().normalize()
        val visited = LinkedHashSet<Triple<String, String?, Int>>()
        // IO-04: filesystem errors (permission denied, disk full, ...) surface as exit-15 errors naming the path.
        return withFilesystemErrorsWrapped(normalizedDir) {
            saveInternal(
                target = target,
                targetDir = normalizedDir,
                partial = partial,
                downstreamTargets = downstreamTargets,
                windowsSafe = windowsSafe,
                visited = visited,
            )
        }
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

        // IO-04: refuse foreign targets, write the in-progress marker FIRST, then remove any prior
        // `metadata.json` on re-save so a failed save never looks complete but stays resumable.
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
            targetDir.resolve(METADATA_FILE),
            JsonCodec.encode(SavedRunMetadata.serializer(), metadata, pretty = true),
        )
        // IO-04: the archive is committed; only now drop the in-progress marker.
        withContext(ioDispatcher) {
            Files.deleteIfExists(targetDir.resolve(IN_PROGRESS_MARKER))
        }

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
                withContext(ioDispatcher) {
                    Files.createDirectories(artifactsDir)
                }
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
        // IO-04: same refusal rules as `checkSaveTarget` (symlink, non-directory, foreign non-empty folder).
        if (inspectSaveTarget(targetDir, expectedRunId) == TargetState.ABSENT) {
            Files.createDirectories(targetDir)
        }
        // IO-04: in-progress marker FIRST, so a retry of the same run recognises an interrupted archive.
        AtomicFileWriter.writeUtf8(
            targetDir.resolve(IN_PROGRESS_MARKER),
            JsonCodec.encode(
                ArchiveInProgressMarker.serializer(),
                ArchiveInProgressMarker(schemaVersion = JSON_SCHEMA_VERSION, runId = expectedRunId),
                pretty = true,
            ),
        )
        // IO-04: remove previous completion marker before cleaning so a failed re-save never appears complete.
        Files.deleteIfExists(targetDir.resolve(METADATA_FILE))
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

    companion object {
        /** IO-04: in-progress marker written first by every save and removed after `metadata.json`. */
        const val IN_PROGRESS_MARKER: String = ".jks-incomplete.json"

        private const val METADATA_FILE = "metadata.json"

        /**
         * Read-only `IO-04` pre-check of a save target; creates and deletes nothing.
         *
         * [expectedRunId] is the canonical run ID the archive will carry (see [expectedRunId]); `null` means a run
         * that has not been triggered yet, so the target must be absent or empty.
         *
         * @throws UsageException (exit `10`) when the target or its nearest existing ancestor is not a directory,
         *   the target is a symlink, or the target is a non-empty folder without a `metadata.json` or
         *   in-progress marker for [expectedRunId].
         * @throws RuntimeJksException (exit `15`) when the filesystem cannot be inspected (e.g. permission denied).
         */
        @Spec("IO-04")
        fun checkSaveTarget(
            targetDir: Path,
            expectedRunId: String?,
        ) {
            val normalizedDir = targetDir.toAbsolutePath().normalize()
            withFilesystemErrorsWrapped(normalizedDir) { inspectSaveTarget(normalizedDir, expectedRunId) }
        }

        /** Canonical run ID that [RunArchiver.save] records in `metadata.json` and the marker for [target]. */
        @Spec("IO-04")
        fun expectedRunId(target: ArchiveTarget): String =
            RunId(job = target.jobDisplayName, child = target.child, ref = RunRef.BuildNumber(target.buildNumber))
                .canonical()

        private fun inspectSaveTarget(
            dir: Path,
            expectedRunId: String?,
        ): TargetState =
            when {
                Files.isSymbolicLink(dir) ->
                    throw UsageException("Refusing symbolic link target directory '$dir' (IO-04)")
                !Files.exists(dir, LinkOption.NOFOLLOW_LINKS) -> {
                    requireDirectoryAncestor(dir)
                    TargetState.ABSENT
                }
                !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) ->
                    throw UsageException("Target path '$dir' exists and is not a directory (IO-04)")
                isEmptyDirectory(dir) -> TargetState.EMPTY
                expectedRunId == null ->
                    throw UsageException(
                        "Target directory '$dir' is not empty. Choose a fresh or empty directory for a new run (IO-04).",
                    )
                else -> {
                    requireOwnArchive(dir, expectedRunId)
                    TargetState.OWN_ARCHIVE
                }
            }

        private fun requireDirectoryAncestor(dir: Path) {
            var ancestor = dir.parent
            while (ancestor != null && !Files.exists(ancestor, LinkOption.NOFOLLOW_LINKS)) {
                ancestor = ancestor.parent
            }
            // Ancestors may be symlinks to directories (e.g. macOS `/var`); only the target itself must not be.
            if (ancestor != null && !Files.isDirectory(ancestor)) {
                throw UsageException(
                    "Cannot create target directory '$dir': '$ancestor' exists and is not a directory (IO-04)",
                )
            }
        }

        private fun isEmptyDirectory(dir: Path): Boolean = Files.list(dir).use { !it.findFirst().isPresent }

        private fun requireOwnArchive(
            dir: Path,
            expectedRunId: String,
        ) {
            val savedRunId = readOwnerRunId(dir, METADATA_FILE) { JsonCodec.decode(SavedRunMetadata.serializer(), it).runId }
            val markerRunId = readOwnerRunId(dir, IN_PROGRESS_MARKER, ::decodeMarkerRunId)
            when {
                savedRunId != null && savedRunId != expectedRunId ->
                    throw UsageException(
                        "Target directory '$dir' already holds saved run '$savedRunId'; " +
                            "refusing to mix with '$expectedRunId'. Choose a different target directory (IO-04).",
                    )
                markerRunId != null && markerRunId != expectedRunId ->
                    throw UsageException(
                        "Target directory '$dir' holds an interrupted save of run '$markerRunId'; " +
                            "refusing to mix with '$expectedRunId'. Choose a different target directory (IO-04).",
                    )
                savedRunId == null && markerRunId == null ->
                    throw UsageException(
                        "Target directory '$dir' is not empty and does not hold a jks archive for '$expectedRunId'. " +
                            "Choose a fresh or empty directory (IO-04).",
                    )
            }
        }

        /** Returns the `run_id` recorded in [fileName], `null` when absent; symlinked or unreadable files are foreign. */
        private fun readOwnerRunId(
            dir: Path,
            fileName: String,
            decodeRunId: (String) -> String,
        ): String? {
            val file = dir.resolve(fileName)
            return when {
                Files.isSymbolicLink(file) ->
                    throw UsageException("Refusing symbolic link '$fileName' in '$dir' (IO-04)")
                !Files.exists(file, LinkOption.NOFOLLOW_LINKS) -> null
                else ->
                    try {
                        require(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
                        decodeRunId(FileIo.readUtf8(file))
                    } catch (_: Exception) {
                        throw UsageException(
                            "Target directory '$dir' contains an unreadable '$fileName'. Choose a fresh directory (IO-04).",
                        )
                    }
            }
        }

        private fun decodeMarkerRunId(content: String): String {
            val marker = JsonCodec.decode(ArchiveInProgressMarker.serializer(), content)
            require(marker.schemaVersion == JSON_SCHEMA_VERSION) { "unsupported schema_version ${marker.schemaVersion}" }
            return marker.runId
        }

        private inline fun <T> withFilesystemErrorsWrapped(
            targetDir: Path,
            block: () -> T,
        ): T =
            try {
                block()
            } catch (e: IOException) {
                throw filesystemFailure(targetDir, e)
            } catch (e: UncheckedIOException) {
                throw filesystemFailure(targetDir, e.cause ?: IOException(e.message))
            }

        private fun filesystemFailure(
            targetDir: Path,
            e: IOException,
        ): RuntimeJksException {
            val failedPath = (e as? FileSystemException)?.file
            val location = if (failedPath == null || failedPath == targetDir.toString()) "" else " at '$failedPath'"
            val reason =
                when (e) {
                    is AccessDeniedException -> "permission denied"
                    is NoSuchFileException -> "no such file or directory"
                    is FileSystemException -> e.reason ?: e.javaClass.simpleName
                    else -> e.message ?: e.javaClass.simpleName
                }
            return RuntimeJksException("Failed to save run archive to '$targetDir'$location: $reason (IO-04)", e)
        }
    }

    private enum class TargetState { ABSENT, EMPTY, OWN_ARCHIVE }
}

/** `IO-04` in-progress marker (`.jks-incomplete.json`) payload; `schema_version` is required. */
@Serializable
private data class ArchiveInProgressMarker(
    @SerialName("schema_version")
    val schemaVersion: Int,
    @SerialName("run_id")
    val runId: String,
)

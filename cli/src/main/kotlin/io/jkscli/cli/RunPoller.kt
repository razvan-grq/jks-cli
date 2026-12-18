package io.jkscli.cli

import io.jkscli.core.config.ResolvedProfileConfig
import io.jkscli.core.model.ExitCode
import io.jkscli.core.model.JksException
import io.jkscli.core.model.RunId
import io.jkscli.core.model.RunRef
import io.jkscli.core.model.RunStatus
import io.jkscli.core.model.RuntimeJksException
import io.jkscli.core.model.Slugger
import io.jkscli.core.model.Spec
import io.jkscli.jenkins.ArchiveTarget
import io.jkscli.jenkins.JenkinsClient
import io.jkscli.jenkins.RunArchiver
import kotlinx.coroutines.CancellationException
import java.nio.file.Path

private const val MAX_TRANSIENT_POLL_RETRIES: Int = 2
private const val QUEUE_HANDOFF_POLL_MILLIS: Long = 1_000L

internal data class WatchedTarget(
    val jenkinsJobPath: String,
    val jobDisplayName: String,
    val child: String?,
    var currentRef: RunRef,
    var transientErrors: Int = 0,
) {
    fun canonicalRunId(): String = RunId(null, jobDisplayName, child, currentRef).canonical()
}

internal sealed interface QueueHandoffResult {
    data class Assigned(val buildNumber: Int) : QueueHandoffResult

    data class StillQueued(val queueId: Long) : QueueHandoffResult

    data class Cancelled(val queueId: Long) : QueueHandoffResult
}

/**
 * Shared polling and archiving engine for `run watch` and `run start --watch --save`
 * (`COMMANDS-06`, `COMMANDS-07`, `IO-04`, `TRIGGER-05`).
 */
@Spec("COMMANDS-06", "COMMANDS-07", "COMMANDS-03", "IO-04", "TRIGGER-05", "CLI-06")
internal class RunPoller(
    private val ctx: CliContext,
    private val client: JenkinsClient,
    private val profile: ResolvedProfileConfig,
    private val onInfo: (String) -> Unit,
    private val onErr: (String) -> Unit,
) {
    suspend fun waitForQueueHandoff(
        target: WatchedTarget,
        queueId: Long,
        queueTimeoutMillis: Long,
        maxDeadlineMillis: Long? = null,
    ): QueueHandoffResult {
        if (queueTimeoutMillis == 0L) {
            return QueueHandoffResult.StillQueued(queueId)
        }
        val queueDeadlineMs = DurationParser.computeDeadlineMillis(ctx.deps.nowMillis(), queueTimeoutMillis)
        val deadlineMs = if (maxDeadlineMillis != null) minOf(queueDeadlineMs, maxDeadlineMillis) else queueDeadlineMs
        var transientErrors = 0
        while (true) {
            val (item, nextErrors) = fetchQueueItemWithRetry(target, queueId, transientErrors)
            transientErrors = nextErrors
            val resolved = item?.let { evaluateHandoffItem(target, queueId, it) }
            if (resolved != null) return resolved
            if (ctx.deps.nowMillis() >= deadlineMs) {
                return QueueHandoffResult.StillQueued(queueId)
            }
            val remaining = (deadlineMs - ctx.deps.nowMillis()).coerceAtLeast(0L)
            ctx.deps.sleepMillis(minOf(QUEUE_HANDOFF_POLL_MILLIS, remaining))
        }
    }

    private suspend fun fetchQueueItemWithRetry(
        target: WatchedTarget,
        queueId: Long,
        currentErrors: Int,
    ): Pair<io.jkscli.core.model.QueueItem?, Int> =
        try {
            client.getQueueItem(queueId) to 0
        } catch (e: RuntimeJksException) {
            val nextErrors = currentErrors + 1
            if (nextErrors > MAX_TRANSIENT_POLL_RETRIES) throw e
            onErr(
                "Warning: transient error polling ${TerminalSanitizer.sanitizeCell(target.canonicalRunId())} " +
                    "(retry $nextErrors/$MAX_TRANSIENT_POLL_RETRIES): ${TerminalSanitizer.sanitizeCell(e.message)}",
            )
            null to nextErrors
        }

    private fun evaluateHandoffItem(
        target: WatchedTarget,
        queueId: Long,
        item: io.jkscli.core.model.QueueItem,
    ): QueueHandoffResult? {
        RunDiscovery.verifyQueueItemMatchesJob(
            item = item,
            jenkinsJobPath = target.jenkinsJobPath,
            child = target.child,
            baseUrl = client.config.normalizedBaseUrl,
        )
        if (item.cancelled) {
            return QueueHandoffResult.Cancelled(queueId)
        }
        val assigned = item.executableNumber ?: return null
        target.currentRef = RunRef.BuildNumber(assigned)
        return QueueHandoffResult.Assigned(assigned)
    }

    suspend fun pollTargetsSharedLoop(
        targets: List<WatchedTarget>,
        intervalMs: Long,
        deadlineMs: Long?,
        saveRoot: Path?,
        multiRunLayout: Boolean,
        streamHumanEntries: Boolean = true,
    ): RunWatchJson {
        val pending = targets.toMutableList()
        val completed = mutableListOf<WatchResultEntryJson>()

        while (pending.isNotEmpty()) {
            pollSinglePass(pending, completed, saveRoot, multiRunLayout, streamHumanEntries)
            if (pending.isEmpty()) break

            if (isPastDeadline(deadlineMs)) {
                recordTimeouts(pending, completed, streamHumanEntries)
                break
            }
            val sleepMs = computeClampedSleepMillis(intervalMs, deadlineMs)
            ctx.deps.sleepMillis(sleepMs)
        }

        val exitCodes =
            completed.map { entry ->
                ExitCode.entries.firstOrNull { it.code == entry.exitCode } ?: ExitCode.RUNTIME_ERROR
            }
        return RunWatchJson(
            profile = profile.name,
            exitCode = ExitCode.highestSeverity(exitCodes).code,
            results = completed,
        )
    }

    private suspend fun pollSinglePass(
        pending: MutableList<WatchedTarget>,
        completed: MutableList<WatchResultEntryJson>,
        saveRoot: Path?,
        multiRunLayout: Boolean,
        streamHumanEntries: Boolean,
    ) {
        val iterator = pending.iterator()
        while (iterator.hasNext()) {
            val target = iterator.next()
            val finishedEntry =
                pollTargetWithIsolation(target, saveRoot, multiRunLayout) ?: continue
            completed.add(finishedEntry)
            iterator.remove()
            if (streamHumanEntries) {
                emitStreamedEntry(finishedEntry)
            }
        }
    }

    private suspend fun pollTargetWithIsolation(
        target: WatchedTarget,
        saveRoot: Path?,
        multiRunLayout: Boolean,
    ): WatchResultEntryJson? =
        try {
            val result = checkTargetOnce(target, saveRoot, multiRunLayout)
            target.transientErrors = 0
            result
        } catch (e: RuntimeJksException) {
            handleTransientPollFailure(target, multiRunLayout, e)
        } catch (e: JksException) {
            if (!multiRunLayout) throw e
            buildIsolatedErrorEntry(target, e)
        }

    private fun handleTransientPollFailure(
        target: WatchedTarget,
        multiRunLayout: Boolean,
        error: RuntimeJksException,
    ): WatchResultEntryJson? {
        target.transientErrors += 1
        if (target.transientErrors <= MAX_TRANSIENT_POLL_RETRIES) {
            onErr(
                "Warning: transient error polling ${TerminalSanitizer.sanitizeCell(target.canonicalRunId())} " +
                    "(retry ${target.transientErrors}/$MAX_TRANSIENT_POLL_RETRIES): ${TerminalSanitizer.sanitizeCell(error.message)}",
            )
            return null
        }
        if (!multiRunLayout) throw error
        return buildIsolatedErrorEntry(target, error)
    }

    private fun buildIsolatedErrorEntry(
        target: WatchedTarget,
        error: JksException,
    ): WatchResultEntryJson {
        val runId = target.canonicalRunId()
        val status = if (target.currentRef is RunRef.QueueId) RunStatus.QUEUED else RunStatus.RUNNING
        onErr("Error: ${TerminalSanitizer.sanitizeCell(runId)}: ${TerminalSanitizer.sanitizeCell(error.message)}")
        return WatchResultEntryJson(
            profile = profile.name,
            runId = runId,
            status = status,
            exitCode = error.exitCode.code,
            error = error.message,
        )
    }

    private suspend fun checkTargetOnce(
        target: WatchedTarget,
        saveRoot: Path?,
        multiRunLayout: Boolean,
    ): WatchResultEntryJson? =
        when (val ref = target.currentRef) {
            is RunRef.QueueId -> checkQueueTarget(target, ref, saveRoot, multiRunLayout)
            is RunRef.BuildNumber -> checkBuildTarget(target, ref.number, saveRoot, multiRunLayout)
        }

    private suspend fun checkQueueTarget(
        target: WatchedTarget,
        ref: RunRef.QueueId,
        saveRoot: Path?,
        multiRunLayout: Boolean,
    ): WatchResultEntryJson? {
        val item = client.getQueueItem(ref.id)
        RunDiscovery.verifyQueueItemMatchesJob(
            item = item,
            jenkinsJobPath = target.jenkinsJobPath,
            child = target.child,
            baseUrl = client.config.normalizedBaseUrl,
        )
        if (item.cancelled) {
            return WatchResultEntryJson(
                profile = profile.name,
                runId = RunId(null, target.jobDisplayName, target.child, ref).canonical(),
                status = RunStatus.ABORTED,
                exitCode = ExitCode.QUEUE_CANCELLED.code,
            )
        }
        val assignedNumber = item.executableNumber ?: return null
        target.currentRef = RunRef.BuildNumber(assignedNumber)
        return checkBuildTarget(target, assignedNumber, saveRoot, multiRunLayout)
    }

    private suspend fun checkBuildTarget(
        target: WatchedTarget,
        buildNumber: Int,
        saveRoot: Path?,
        multiRunLayout: Boolean,
    ): WatchResultEntryJson? {
        val details =
            client.getRun(
                jenkinsJobPath = target.jenkinsJobPath,
                child = target.child,
                buildNumber = buildNumber,
                profileName = profile.name,
                jobDisplayName = target.jobDisplayName,
            )
        if (details.summary.status.isActive) return null

        val downstream =
            RunDiscovery.discoverDownstream(
                client = client,
                profile = profile,
                parentJobPath = target.jenkinsJobPath,
                parentChild = target.child,
                parentNumber = buildNumber,
            )

        var savedPath: String? = null
        var saveError: String? = null
        if (saveRoot != null) {
            try {
                savedPath = archiveCompletedRun(target, buildNumber, saveRoot, multiRunLayout, downstream)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // IO-04: catch both JksException and filesystem I/O errors; preserve the run's true terminal Jenkins status.
                saveError = e.message?.takeIf { it.isNotBlank() } ?: e::class.simpleName ?: "save failed"
                onErr(
                    "Error: failed to save ${TerminalSanitizer.sanitizeCell(details.summary.runId)}: " +
                        TerminalSanitizer.sanitizeCell(saveError),
                )
            }
        }

        val runExit = ExitCode.fromRunStatus(details.summary.status)
        // CLI-01 / IO-04: tool/save errors (exit 15) always take precedence over build outcome codes (0..4)
        // while preserving the real terminal Jenkins status in JSON `status`.
        val entryExit = if (saveError != null) ExitCode.RUNTIME_ERROR else runExit

        return WatchResultEntryJson(
            profile = profile.name,
            runId = details.summary.runId,
            status = details.summary.status,
            exitCode = entryExit.code,
            durationMillis = details.summary.durationMillis,
            downstream = downstream.map { it.ref },
            savedTo = savedPath,
            saveError = saveError,
        )
    }

    private suspend fun archiveCompletedRun(
        target: WatchedTarget,
        buildNumber: Int,
        saveRoot: Path,
        multiRunLayout: Boolean,
        downstream: List<DiscoveredDownstream>,
    ): String {
        val destDir =
            if (multiRunLayout) {
                saveRoot.resolve(Slugger.runDirectoryName(target.jobDisplayName, target.child, buildNumber))
            } else {
                saveRoot
            }
        val result =
            RunArchiver(client).save(
                target =
                    ArchiveTarget(
                        jenkinsJobPath = target.jenkinsJobPath,
                        child = target.child,
                        buildNumber = buildNumber,
                        profileName = profile.name,
                        jobDisplayName = target.jobDisplayName,
                    ),
                targetDir = destDir,
                downstreamTargets = downstream.map { it.archiveTarget },
            )
        if (result.skippedActiveDownstream.isNotEmpty()) {
            val safeSkipped = result.skippedActiveDownstream.joinToString(", ") { TerminalSanitizer.sanitizeCell(it) }
            onErr("Note: skipped archiving active downstream run(s): $safeSkipped")
        }
        if (result.skippedArtifacts.isNotEmpty()) {
            val safeArtifacts = result.skippedArtifacts.joinToString("; ") { TerminalSanitizer.sanitizeCell(it) }
            onErr("Warning: skipped unsafe artifact(s): $safeArtifacts")
        }
        return result.directory.toString()
    }

    private fun computeClampedSleepMillis(
        intervalMs: Long,
        deadlineMs: Long?,
    ): Long {
        if (deadlineMs == null) return intervalMs
        val remaining = (deadlineMs - ctx.deps.nowMillis()).coerceAtLeast(0L)
        return minOf(intervalMs, remaining)
    }

    private fun recordTimeouts(
        pending: List<WatchedTarget>,
        completed: MutableList<WatchResultEntryJson>,
        streamHumanEntries: Boolean,
    ) {
        for (remaining in pending) {
            val status = if (remaining.currentRef is RunRef.QueueId) RunStatus.QUEUED else RunStatus.RUNNING
            val timeoutEntry =
                WatchResultEntryJson(
                    profile = profile.name,
                    runId = RunId(null, remaining.jobDisplayName, remaining.child, remaining.currentRef).canonical(),
                    status = status,
                    exitCode = ExitCode.WATCH_TIMEOUT.code,
                )
            completed.add(timeoutEntry)
            if (streamHumanEntries) {
                emitStreamedEntry(timeoutEntry)
            }
        }
    }

    private fun emitStreamedEntry(entry: WatchResultEntryJson) {
        if (!ctx.global.json) {
            onInfo(formatWatchEntry(entry))
        }
    }

    private fun isPastDeadline(deadlineMs: Long?): Boolean =
        deadlineMs != null && ctx.deps.nowMillis() >= deadlineMs

    fun formatWatchEntry(entry: WatchResultEntryJson): String {
        if (ctx.global.quiet) {
            return "${entry.runId} ${entry.status.wireName}"
        }
        val clean = TerminalSanitizer::sanitizeCell
        val safeRunId = clean(entry.runId)
        val dur = DurationParser.formatMillis(entry.durationMillis)
        val savedSuffix = entry.savedTo?.let { " saved=${clean(it)}" } ?: ""
        val dsSuffix =
            if (entry.downstream.isNotEmpty()) {
                " downstream=[${entry.downstream.joinToString(", ") { "${clean(it.runId)}:${it.status.wireName}" }}]"
            } else {
                ""
            }
        val statusText = styleStatusText(entry.status.wireName, CellStyle.forRunStatus(entry.status))
        return "$safeRunId  $statusText  $dur$dsSuffix$savedSuffix"
    }

    private fun styleStatusText(
        text: String,
        style: CellStyle,
    ): String {
        val sgr = style.sgr
        return if (ctx.useColor() && sgr != null) "\u001b[${sgr}m$text\u001b[0m" else text
    }
}

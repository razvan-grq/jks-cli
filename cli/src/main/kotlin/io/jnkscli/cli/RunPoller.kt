package io.jnkscli.cli

import io.jnkscli.core.config.ResolvedProfileConfig
import io.jnkscli.core.model.ExitCode
import io.jnkscli.core.model.JnksException
import io.jnkscli.core.model.NotificationOutcome
import io.jnkscli.core.model.RunId
import io.jnkscli.core.model.RunRef
import io.jnkscli.core.model.RunStatus
import io.jnkscli.core.model.RuntimeJnksException
import io.jnkscli.core.model.Slugger
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.WatchCompletionEvent
import io.jnkscli.core.model.WatchEventKey
import io.jnkscli.core.text.displayMessage
import io.jnkscli.jenkins.ArchiveTarget
import io.jnkscli.jenkins.JenkinsClient
import io.jnkscli.jenkins.RunArchiver
import kotlinx.coroutines.CancellationException
import java.nio.file.Path

/**
 * Shared polling and archiving engine for `run watch` and `run start --watch --save`
 * (`COMMANDS-06`, `COMMANDS-07`, `COMMANDS-10`, `IO-04`, `TRIGGER-05`).
 */
@Spec("COMMANDS-06", "COMMANDS-07", "COMMANDS-03", "COMMANDS-10", "IO-04", "TRIGGER-05", "CLI-06")
internal class RunPoller(
    private val ctx: CliContext,
    private val client: JenkinsClient,
    private val profile: ResolvedProfileConfig,
    private val onInfo: (String) -> Unit,
    private val onErr: (String) -> Unit,
) {
    private val handoffWaiter = QueueHandoffWaiter(ctx, client, onErr)

    suspend fun waitForQueueHandoff(
        target: WatchedTarget,
        queueId: Long,
        queueTimeoutMillis: Long,
        maxDeadlineMillis: Long? = null,
    ): QueueHandoffResult =
        handoffWaiter.waitForQueueHandoff(target, queueId, queueTimeoutMillis, maxDeadlineMillis)

    suspend fun pollTargetsSharedLoop(
        targets: List<WatchedTarget>,
        intervalMs: Long,
        deadlineMs: Long?,
        saveRoot: Path?,
        multiRunLayout: Boolean,
        streamHumanEntries: Boolean = true,
        onPassEvents: ((List<WatchCompletionEvent>) -> Unit)? = null,
    ): RunWatchJson =
        pollTargets(
            targets = targets,
            options =
                WatchPollOptions(
                    intervalMs = intervalMs,
                    deadlineMs = deadlineMs,
                    saveRoot = saveRoot,
                    multiRunLayout = multiRunLayout,
                    streamHumanEntries = streamHumanEntries,
                    onPassEvents = onPassEvents,
                ),
        )

    fun formatWatchEntry(entry: WatchResultEntryJson): String = WatchEntryFormatter.format(ctx, entry)

    private suspend fun pollTargets(
        targets: List<WatchedTarget>,
        options: WatchPollOptions,
    ): RunWatchJson {
        val pending = targets.toMutableList()
        val completed =
            buildList {
                while (pending.isNotEmpty()) {
                    addAll(pollPass(pending, options))
                    if (pending.isEmpty()) break
                    if (isPastDeadline(options.deadlineMs)) {
                        addAll(buildTimeoutEntries(pending, options.streamHumanEntries))
                        break
                    }
                    sleepUntilNextPass(options)
                }
            }

        val exitCodes = completed.map { ExitCode.fromCode(it.exitCode) }
        return RunWatchJson(
            profile = profile.name,
            exitCode = ExitCode.highestSeverity(exitCodes).code,
            results = completed,
        )
    }

    /** Polls every pending target once, removing and returning those that finished. */
    suspend fun pollPass(
        pending: MutableList<WatchedTarget>,
        options: WatchPollOptions,
    ): List<WatchResultEntryJson> {
        val passEvents = mutableListOf<WatchCompletionEvent>()
        val finished =
            buildList {
                val iterator = pending.iterator()
                while (iterator.hasNext()) {
                    val target = iterator.next()
                    when (val outcome = pollTargetWithIsolation(target, options)) {
                        PollTargetOutcome.Pending -> continue
                        is PollTargetOutcome.Finished -> {
                            add(outcome.entry)
                            outcome.notificationEvent?.let(passEvents::add)
                            iterator.remove()
                            if (options.streamHumanEntries) {
                                emitStreamedEntry(outcome.entry)
                            }
                        }
                    }
                }
            }
        // COMMANDS-10: notify once per completed pass independently of human/JSON rendering and remaining pending targets.
        if (passEvents.isNotEmpty()) {
            options.onPassEvents?.invoke(passEvents)
        }
        return finished
    }

    private suspend fun pollTargetWithIsolation(
        target: WatchedTarget,
        options: WatchPollOptions,
    ): PollTargetOutcome =
        try {
            val outcome = checkTargetOnce(target, options)
            target.transientErrors = 0
            target.hasBeenPolled = true
            outcome
        } catch (e: RuntimeJnksException) {
            handleTransientPollFailure(target, options, e)
        } catch (e: JnksException) {
            if (!options.multiRunLayout) throw e
            PollTargetOutcome.Finished(buildIsolatedErrorEntry(target, e))
        }

    private fun handleTransientPollFailure(
        target: WatchedTarget,
        options: WatchPollOptions,
        error: RuntimeJnksException,
    ): PollTargetOutcome {
        target.transientErrors += 1
        val maxRetries = target.maxTransientRetries(options.intervalMs)
        if (target.transientErrors <= maxRetries) {
            onErr(
                "Warning: transient error polling ${TerminalSanitizer.sanitizeCell(target.canonicalRunId())} " +
                    "(retry ${target.transientErrors}/$maxRetries): ${TerminalSanitizer.sanitizeCell(error.message)}",
            )
            return PollTargetOutcome.Pending
        }
        if (!options.multiRunLayout) throw error
        return PollTargetOutcome.Finished(buildIsolatedErrorEntry(target, error))
    }

    private fun buildIsolatedErrorEntry(
        target: WatchedTarget,
        error: JnksException,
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
        options: WatchPollOptions,
    ): PollTargetOutcome =
        when (val ref = target.currentRef) {
            is RunRef.QueueId -> checkQueueTarget(target, ref, options)
            is RunRef.BuildNumber -> checkBuildTarget(target, ref.number, options)
        }

    private suspend fun checkQueueTarget(
        target: WatchedTarget,
        ref: RunRef.QueueId,
        options: WatchPollOptions,
    ): PollTargetOutcome {
        val item = client.getQueueItem(ref.id)
        RunDiscovery.verifyQueueItemMatchesJob(
            item = item,
            jenkinsJobPath = target.jenkinsJobPath,
            child = target.child,
            baseUrl = client.config.normalizedBaseUrl,
        )
        if (item.cancelled) {
            return PollTargetOutcome.Finished(
                entry =
                    WatchResultEntryJson(
                        profile = profile.name,
                        runId = RunId(null, target.jobDisplayName, target.child, ref).canonical(),
                        status = RunStatus.ABORTED,
                        exitCode = ExitCode.QUEUE_CANCELLED.code,
                    ),
                notificationEvent =
                    WatchCompletionEvent(
                        key = WatchEventKey(profile.name, target.jenkinsJobPath, target.child, ref),
                        configuredJobAlias = target.configuredJobAlias,
                        ref = ref,
                        outcome = NotificationOutcome.QUEUE_CANCELLED,
                        durationMillis = null,
                    ),
            )
        }
        val assignedNumber = item.executableNumber ?: return PollTargetOutcome.Pending
        target.currentRef = RunRef.BuildNumber(assignedNumber)
        return checkBuildTarget(target, assignedNumber, options)
    }

    private suspend fun checkBuildTarget(
        target: WatchedTarget,
        buildNumber: Int,
        options: WatchPollOptions,
    ): PollTargetOutcome {
        val details =
            client.getRun(
                jenkinsJobPath = target.jenkinsJobPath,
                child = target.child,
                buildNumber = buildNumber,
                profileName = profile.name,
                jobDisplayName = target.jobDisplayName,
            )
        if (details.summary.status.isActive) return PollTargetOutcome.Pending

        val warnings = WarningLog(onErr)
        val downstream =
            RunDiscovery.discoverDownstream(
                client = client,
                profile = profile,
                parent =
                    DownstreamParent(target.jenkinsJobPath, target.child, buildNumber, details.summary.timestampMillis),
                onWarning = warnings::warn,
            )
        val discovery = DownstreamDiscoveryResult(downstream, warnings.messages)
        val saveOutcome = saveCompletedRunIfRequested(target, buildNumber, details.summary.runId, options, discovery)
        return buildCompletedOutcome(target, buildNumber, details.summary, discovery, saveOutcome)
    }

    private fun buildCompletedOutcome(
        target: WatchedTarget,
        buildNumber: Int,
        summary: io.jnkscli.core.model.RunSummary,
        discovery: DownstreamDiscoveryResult,
        saveOutcome: SaveRunOutcome,
    ): PollTargetOutcome.Finished {
        val savedPath = (saveOutcome as? SaveRunOutcome.Saved)?.directory
        val saveError = (saveOutcome as? SaveRunOutcome.Failed)?.errorMessage

        // CLI-01 / IO-04: tool/save errors (exit 15) always take precedence over build outcome codes (0..4)
        // while preserving the real terminal Jenkins status in JSON `status`.
        val entryExit =
            if (saveOutcome is SaveRunOutcome.Failed) {
                ExitCode.RUNTIME_ERROR
            } else {
                ExitCode.fromRunStatus(summary.status)
            }

        val notificationEvent =
            NotificationOutcome.fromTerminalRunStatus(summary.status)?.let { outcome ->
                val buildRef = RunRef.BuildNumber(buildNumber)
                WatchCompletionEvent(
                    key = WatchEventKey(profile.name, target.jenkinsJobPath, target.child, buildRef),
                    configuredJobAlias = target.configuredJobAlias,
                    ref = buildRef,
                    outcome = outcome,
                    durationMillis = summary.durationMillis,
                )
            }

        return PollTargetOutcome.Finished(
            entry =
                WatchResultEntryJson(
                    profile = profile.name,
                    runId = summary.runId,
                    status = summary.status,
                    exitCode = entryExit.code,
                    durationMillis = summary.durationMillis,
                    downstream = discovery.runs.map(DiscoveredDownstream::ref),
                    savedTo = savedPath,
                    saveError = saveError,
                    warnings = discovery.warnings,
                ),
            notificationEvent = notificationEvent,
        )
    }

    private suspend fun saveCompletedRunIfRequested(
        target: WatchedTarget,
        buildNumber: Int,
        runId: String,
        options: WatchPollOptions,
        discovery: DownstreamDiscoveryResult,
    ): SaveRunOutcome {
        val saveRoot = options.saveRoot ?: return SaveRunOutcome.NotRequested
        return try {
            SaveRunOutcome.Saved(archiveCompletedRun(target, buildNumber, saveRoot, options.multiRunLayout, discovery))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // IO-04: catch both JnksException and filesystem I/O errors; preserve the run's true terminal Jenkins status.
            val message = e.displayMessage("save failed")
            onErr("Error: failed to save ${TerminalSanitizer.sanitizeCell(runId)}: ${TerminalSanitizer.sanitizeCell(message)}")
            SaveRunOutcome.Failed(message)
        }
    }

    private suspend fun archiveCompletedRun(
        target: WatchedTarget,
        buildNumber: Int,
        saveRoot: Path,
        multiRunLayout: Boolean,
        discovery: DownstreamDiscoveryResult,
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
                downstreamTargets = discovery.runs.map(DiscoveredDownstream::archiveTarget),
                warnings = discovery.warnings,
            )
        ArchiveOutcomeReporter.emitArchiveWarnings(result, onErr)
        return result.directory.toString()
    }

    suspend fun sleepUntilNextPass(options: WatchPollOptions) =
        ctx.deps.sleepMillis(computeClampedSleepMillis(options.intervalMs, options.deadlineMs))

    private fun computeClampedSleepMillis(
        intervalMs: Long,
        deadlineMs: Long?,
    ): Long {
        if (deadlineMs == null) return intervalMs
        val remaining = (deadlineMs - ctx.deps.nowMillis()).coerceAtLeast(0L)
        return minOf(intervalMs, remaining)
    }

    fun buildTimeoutEntries(
        pending: List<WatchedTarget>,
        streamHumanEntries: Boolean,
    ): List<WatchResultEntryJson> =
        pending.map { remaining ->
            val status = if (remaining.currentRef is RunRef.QueueId) RunStatus.QUEUED else RunStatus.RUNNING
            val timeoutEntry =
                WatchResultEntryJson(
                    profile = profile.name,
                    runId = RunId(null, remaining.jobDisplayName, remaining.child, remaining.currentRef).canonical(),
                    status = status,
                    exitCode = ExitCode.WATCH_TIMEOUT.code,
                )
            if (streamHumanEntries) {
                emitStreamedEntry(timeoutEntry)
            }
            timeoutEntry
        }

    private fun emitStreamedEntry(entry: WatchResultEntryJson) {
        if (!ctx.global.json) {
            onInfo(formatWatchEntry(entry))
        }
    }

    fun isPastDeadline(deadlineMs: Long?): Boolean =
        deadlineMs != null && ctx.deps.nowMillis() >= deadlineMs
}

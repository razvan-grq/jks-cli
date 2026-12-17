package io.jkscli.cli

import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import io.jkscli.core.config.ContextResolver
import io.jkscli.core.config.ResolvedProfileConfig
import io.jkscli.core.io.JsonCodec
import io.jkscli.core.model.ExitCode
import io.jkscli.core.model.JksException
import io.jkscli.core.model.RunId
import io.jkscli.core.model.RunRef
import io.jkscli.core.model.RunStatus
import io.jkscli.core.model.RuntimeJksException
import io.jkscli.core.model.Slugger
import io.jkscli.core.model.Spec
import io.jkscli.core.model.UsageException
import io.jkscli.jenkins.ArchiveTarget
import io.jkscli.jenkins.JenkinsClient
import io.jkscli.jenkins.RunArchiver
import kotlinx.coroutines.runBlocking
import java.nio.file.Path

private const val MAX_TRANSIENT_POLL_RETRIES: Int = 2

private data class WatchedTarget(
    val jenkinsJobPath: String,
    val jobDisplayName: String,
    val child: String?,
    var currentRef: RunRef,
    var transientErrors: Int = 0,
) {
    fun canonicalRunId(): String = RunId(null, jobDisplayName, child, currentRef).canonical()
}

/**
 * Watches a single run (`jks run watch <run>`) or all currently active runs in `--mine`
 * (`jks run watch`) using a single shared poll loop so runs report and save immediately as each finishes (`COMMANDS-06`, `COMMANDS-07`, `IO-04`).
 */
@Spec("COMMANDS-06", "COMMANDS-07", "COMMANDS-03", "IO-04", "API-03")
class RunWatchCommand : JksSubcommand(name = "watch") {
    private val runArg by argument(name = "run", help = "$RUN_ID_ARG_HELP (omit to watch all active runs in --mine)").optional()
    private val saveDir by option("--save", help = "Save completed run(s) to this directory")
    private val intervalRaw by option("--interval", help = "Poll interval (default 20s)").default("20s")
    private val timeoutRaw by option("--timeout", help = "Maximum watch duration (default: none)")

    override fun run() {
        val ctx = effectiveContext()
        val intervalMs = validateInterval(ctx)
        val deadlineMs =
            timeoutRaw?.let {
                DurationParser.computeDeadlineMillis(ctx.deps.nowMillis(), DurationParser.parseMillis(it))
            }

        val watchOutcome =
            if (runArg != null) {
                watchSingleRun(ctx, runArg!!, intervalMs, deadlineMs)
            } else {
                watchAllMine(ctx, intervalMs, deadlineMs)
            }

        renderOutcome(ctx, watchOutcome)
        if (watchOutcome.exitCode != ExitCode.SUCCESS.code) {
            throw ProgramResult(watchOutcome.exitCode)
        }
    }

    private fun validateInterval(ctx: CliContext): Long {
        val intervalMs = DurationParser.parseMillis(intervalRaw)
        if (intervalMs < ctx.deps.minPollIntervalMillis) {
            throw UsageException(
                "Poll interval '$intervalRaw' is below the safe minimum of ${DurationParser.formatMillis(ctx.deps.minPollIntervalMillis)} (API-03)",
            )
        }
        return intervalMs
    }

    private fun watchSingleRun(
        ctx: CliContext,
        rawRunId: String,
        intervalMs: Long,
        deadlineMs: Long?,
    ): RunWatchJson {
        val input = ctx.resolveRunInput(rawRunId)
        val target =
            WatchedTarget(
                jenkinsJobPath = input.jenkinsJobPath,
                jobDisplayName = input.jobDisplayName,
                child = input.runId.child,
                currentRef = input.runId.ref,
            )

        return ctx.openClient(input.profile).use { client ->
            runBlocking {
                pollTargetsSharedLoop(
                    ctx = ctx,
                    client = client,
                    profile = input.profile,
                    targets = listOf(target),
                    intervalMs = intervalMs,
                    deadlineMs = deadlineMs,
                    multiRunLayout = false,
                )
            }
        }
    }

    private fun watchAllMine(
        ctx: CliContext,
        intervalMs: Long,
        deadlineMs: Long?,
    ): RunWatchJson {
        val profile = ctx.resolveProfile()
        val gitContext = ctx.gitContext()
        ctx.emitUpstreamWarningIfNeeded(this)
        val inferredJob = ContextResolver.resolveJob(profile, gitContext = gitContext)

        return ctx.openClient(profile).use { client ->
            runBlocking {
                val all = RunDiscovery.collectAllConfiguredRuns(client, profile, onWarning = ctx::warn)
                val mineActive =
                    RunDiscovery.filterMine(
                        allRuns = all,
                        profile = profile,
                        targetJobDisplayName = inferredJob?.displayName,
                        targetBranch = gitContext?.localBranch,
                    ).filter { it.status.isActive }

                if (mineActive.isEmpty()) {
                    return@runBlocking RunWatchJson(
                        profile = profile.name,
                        exitCode = ExitCode.NOTHING_TO_WATCH.code,
                        results = emptyList(),
                    )
                }

                val targets =
                    mineActive.map { active ->
                        val parsed = RunId.parse(active.runId)
                        val fullJobPath = profile.findJobByAliasOrPath(parsed.job)?.path ?: parsed.job
                        WatchedTarget(
                            jenkinsJobPath = fullJobPath,
                            jobDisplayName = parsed.job,
                            child = parsed.child,
                            currentRef = parsed.ref,
                        )
                    }

                pollTargetsSharedLoop(
                    ctx = ctx,
                    client = client,
                    profile = profile,
                    targets = targets,
                    intervalMs = intervalMs,
                    deadlineMs = deadlineMs,
                    multiRunLayout = true,
                )
            }
        }
    }

    private suspend fun pollTargetsSharedLoop(
        ctx: CliContext,
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        targets: List<WatchedTarget>,
        intervalMs: Long,
        deadlineMs: Long?,
        multiRunLayout: Boolean,
    ): RunWatchJson {
        val pending = targets.toMutableList()
        val completed = mutableListOf<WatchResultEntryJson>()
        val saveRoot = saveDir?.let { Path.of(it) }

        while (pending.isNotEmpty()) {
            pollSinglePass(ctx, client, profile, pending, completed, saveRoot, multiRunLayout)
            if (pending.isEmpty()) break

            if (isPastDeadline(ctx, deadlineMs)) {
                recordTimeouts(ctx, profile.name, pending, completed)
                break
            }
            val sleepMs = computeClampedSleepMillis(ctx, intervalMs, deadlineMs)
            ctx.deps.sleepMillis(sleepMs)
        }

        val exitCodes = completed.map { entry -> ExitCode.entries.first { it.code == entry.exitCode } }
        return RunWatchJson(
            profile = profile.name,
            exitCode = ExitCode.highestSeverity(exitCodes).code,
            results = completed,
        )
    }

    private suspend fun pollSinglePass(
        ctx: CliContext,
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        pending: MutableList<WatchedTarget>,
        completed: MutableList<WatchResultEntryJson>,
        saveRoot: Path?,
        multiRunLayout: Boolean,
    ) {
        val iterator = pending.iterator()
        while (iterator.hasNext()) {
            val target = iterator.next()
            val finishedEntry =
                pollTargetWithIsolation(client, profile, target, saveRoot, multiRunLayout) ?: continue
            completed.add(finishedEntry)
            iterator.remove()
            emitStreamedEntry(ctx, finishedEntry)
        }
    }

    private suspend fun pollTargetWithIsolation(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        target: WatchedTarget,
        saveRoot: Path?,
        multiRunLayout: Boolean,
    ): WatchResultEntryJson? =
        try {
            val result = checkTargetOnce(client, profile, target, saveRoot, multiRunLayout)
            target.transientErrors = 0
            result
        } catch (e: RuntimeJksException) {
            handleTransientPollFailure(profile.name, target, multiRunLayout, e)
        } catch (e: JksException) {
            if (!multiRunLayout) throw e
            buildIsolatedErrorEntry(profile.name, target, e)
        }

    private fun handleTransientPollFailure(
        profileName: String,
        target: WatchedTarget,
        multiRunLayout: Boolean,
        error: RuntimeJksException,
    ): WatchResultEntryJson? {
        target.transientErrors += 1
        if (target.transientErrors <= MAX_TRANSIENT_POLL_RETRIES) {
            echo(
                "Warning: transient error polling ${target.canonicalRunId()} " +
                    "(retry ${target.transientErrors}/$MAX_TRANSIENT_POLL_RETRIES): ${error.message}",
                err = true,
            )
            return null
        }
        if (!multiRunLayout) throw error
        return buildIsolatedErrorEntry(profileName, target, error)
    }

    private fun buildIsolatedErrorEntry(
        profileName: String,
        target: WatchedTarget,
        error: JksException,
    ): WatchResultEntryJson {
        val runId = target.canonicalRunId()
        val status = if (target.currentRef is RunRef.QueueId) RunStatus.QUEUED else RunStatus.RUNNING
        echo("Error: $runId: ${error.message}", err = true)
        return WatchResultEntryJson(
            profile = profileName,
            runId = runId,
            status = status,
            exitCode = error.exitCode.code,
            error = error.message,
        )
    }

    private fun computeClampedSleepMillis(
        ctx: CliContext,
        intervalMs: Long,
        deadlineMs: Long?,
    ): Long {
        if (deadlineMs == null) return intervalMs
        val remaining = (deadlineMs - ctx.deps.nowMillis()).coerceAtLeast(0L)
        return minOf(intervalMs, remaining)
    }

    private fun recordTimeouts(
        ctx: CliContext,
        profileName: String,
        pending: List<WatchedTarget>,
        completed: MutableList<WatchResultEntryJson>,
    ) {
        for (remaining in pending) {
            val timeoutEntry = buildTimeoutEntry(profileName, remaining)
            completed.add(timeoutEntry)
            emitStreamedEntry(ctx, timeoutEntry)
        }
    }

    private fun emitStreamedEntry(
        ctx: CliContext,
        entry: WatchResultEntryJson,
    ) {
        if (!ctx.global.json) {
            echo(formatWatchEntry(ctx, entry))
        }
    }

    private fun isPastDeadline(
        ctx: CliContext,
        deadlineMs: Long?,
    ): Boolean = deadlineMs != null && ctx.deps.nowMillis() >= deadlineMs

    private suspend fun checkTargetOnce(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        target: WatchedTarget,
        saveRoot: Path?,
        multiRunLayout: Boolean,
    ): WatchResultEntryJson? =
        when (val ref = target.currentRef) {
            is RunRef.QueueId -> checkQueueTarget(client, profile, target, ref, saveRoot, multiRunLayout)
            is RunRef.BuildNumber -> checkBuildTarget(client, profile, target, ref.number, saveRoot, multiRunLayout)
        }

    private suspend fun checkQueueTarget(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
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
        return checkBuildTarget(client, profile, target, assignedNumber, saveRoot, multiRunLayout)
    }

    private suspend fun checkBuildTarget(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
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
                savedPath = archiveCompletedRun(client, profile.name, target, buildNumber, saveRoot, multiRunLayout, downstream)
            } catch (e: JksException) {
                // IO-04: preserve the run's true terminal Jenkins status even when `--save` fails.
                saveError = e.message
                echo("Error: failed to save ${details.summary.runId}: ${e.message}", err = true)
            }
        }

        val runExit = ExitCode.fromRunStatus(details.summary.status)
        val entryExit =
            if (saveError != null && runExit == ExitCode.SUCCESS) {
                ExitCode.RUNTIME_ERROR
            } else {
                runExit
            }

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
        client: JenkinsClient,
        profileName: String,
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
                        profileName = profileName,
                        jobDisplayName = target.jobDisplayName,
                    ),
                targetDir = destDir,
                downstreamTargets = downstream.map { it.archiveTarget },
            )
        if (result.skippedActiveDownstream.isNotEmpty()) {
            echo(
                "Note: skipped archiving active downstream run(s): ${result.skippedActiveDownstream.joinToString(", ")}",
                err = true,
            )
        }
        if (result.skippedArtifacts.isNotEmpty()) {
            echo(
                "Warning: skipped unsafe artifact(s): ${result.skippedArtifacts.joinToString("; ")}",
                err = true,
            )
        }
        return result.directory.toString()
    }

    private fun buildTimeoutEntry(
        profileName: String,
        target: WatchedTarget,
    ): WatchResultEntryJson {
        val status = if (target.currentRef is RunRef.QueueId) RunStatus.QUEUED else RunStatus.RUNNING
        return WatchResultEntryJson(
            profile = profileName,
            runId = RunId(null, target.jobDisplayName, target.child, target.currentRef).canonical(),
            status = status,
            exitCode = ExitCode.WATCH_TIMEOUT.code,
        )
    }

    private fun renderOutcome(
        ctx: CliContext,
        outcome: RunWatchJson,
    ) {
        when {
            ctx.global.json -> echo(JsonCodec.encode(RunWatchJson.serializer(), outcome))
            outcome.results.isEmpty() && !ctx.global.quiet -> echo("Nothing active to watch.")
            else -> Unit // Non-JSON entries were already streamed immediately as each run completed.
        }
    }

    private fun formatWatchEntry(
        ctx: CliContext,
        entry: WatchResultEntryJson,
    ): String {
        if (ctx.global.quiet) {
            return "${entry.runId} ${entry.status.wireName}"
        }
        val dur = DurationParser.formatMillis(entry.durationMillis)
        val savedSuffix = entry.savedTo?.let { " saved=$it" } ?: ""
        val dsSuffix =
            if (entry.downstream.isNotEmpty()) {
                " downstream=[${entry.downstream.joinToString(", ") { "${it.runId}:${it.status.wireName}" }}]"
            } else {
                ""
            }
        return "${entry.runId}\t${entry.status.wireName}\t$dur$dsSuffix$savedSuffix"
    }
}

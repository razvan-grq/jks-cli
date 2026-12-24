package io.jnkscli.cli

import com.github.ajalt.clikt.completion.CompletionCandidates
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.convert
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.optionalValue
import io.jnkscli.core.config.ContextResolver
import io.jnkscli.core.config.ResolvedProfileConfig
import io.jnkscli.core.io.JsonCodec
import io.jnkscli.core.model.ExitCode
import io.jnkscli.core.model.NotifyMode
import io.jnkscli.core.model.RunRef
import io.jnkscli.core.model.Slugger
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.requireUsage
import io.jnkscli.jenkins.JenkinsClient
import io.jnkscli.jenkins.RunArchiver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.nio.file.Path

/**
 * Watches a single run (`jnks run watch <run>`), the latest or every new run of a job (`-j`, `--follow`), or all
 * currently active runs in `--mine` (`jnks run watch`) using [RunPoller]
 * (`COMMANDS-06`, `COMMANDS-07`, `COMMANDS-10`, `COMMANDS-12`, `IO-04`, `CLI-08`, `CLI-09`).
 */
@Spec("COMMANDS-06", "COMMANDS-07", "COMMANDS-03", "COMMANDS-10", "COMMANDS-12", "IO-04", "API-03", "CLI-08", "CLI-09", "RELEASE-05")
class RunWatchCommand : JnksSubcommand(name = "watch") {
    private val runArg by argument(name = "run", help = "$RUN_ID_ARG_HELP (omit to watch all active runs in --mine)").optional()
    private val jobFlag by option("-j", "--job", help = "Watch the latest run of this job (alias, Jenkins path or link)")
    private val branchFlag by option("-b", "--branch", help = BRANCH_OPTION_HELP)
    private val followFlag by option("--follow", help = "Keep watching --job: report every new build until stopped").flag()
    private val saveDir by option("--save", help = "Save completed run(s) to this directory")
    private val intervalRaw by option("--interval", help = "Poll interval (default 20s)").default("20s")
    private val timeoutRaw by option("--timeout", help = "Maximum watch duration (default: none)")
    private val notifyModes by option(
        "--notify",
        help = "Send desktop notifications on completion (attach =all or =failure; bare means all)",
    ).convert(
        metavar = "MODE",
        completionCandidates = CompletionCandidates.Fixed(NotifyMode.ALL.wireName, NotifyMode.FAILURE.wireName),
    ) { raw ->
        NotifyMode.parse(raw)
    }.optionalValue(NotifyMode.ALL, acceptsUnattachedValue = false).multiple()

    override fun run() {
        val ctx = effectiveContext()
        validateSelection()
        val timing =
            WatchTiming(
                notifyMode = validateNotifyOption(),
                intervalMs = validateInterval(ctx),
                deadlineMs =
                    timeoutRaw?.let {
                        DurationParser.computeDeadlineMillis(ctx.deps.nowMillis(), DurationParser.parseMillis(it))
                    },
            )

        val exitCode = watchSelection(ctx, timing)
        if (exitCode != ExitCode.SUCCESS.code) {
            throw ProgramResult(exitCode)
        }
    }

    private fun watchSelection(
        ctx: CliContext,
        timing: WatchTiming,
    ): Int {
        runArg?.let { return render(ctx, watchSingleRun(ctx, it, timing)) }
        val selection = ctx.selectJob(job = jobFlag, branch = branchFlag)
        val profile = selection.profile
        val jobTarget = JobTarget.of(selection)
        return when {
            jobTarget == null -> render(ctx, watchAllMine(ctx, profile, timing))
            followFlag -> followJob(ctx, profile, jobTarget, timing).code
            else -> render(ctx, watchLatest(ctx, profile, jobTarget, timing))
        }
    }

    private fun validateSelection() {
        requireUsage(runArg == null || (jobFlag == null && branchFlag == null && !followFlag)) {
            "Name either one run or a job (-j/--job, -b/--branch, --follow), not both"
        }
        JobTarget.requireJobForBranch(jobFlag, branchFlag)
        requireUsage(!followFlag || jobFlag != null) { "--follow needs a job: add -j/--job" }
    }

    private fun validateNotifyOption(): NotifyMode? {
        requireUsage(notifyModes.size <= 1) {
            "Option --notify may only be specified once"
        }
        return notifyModes.singleOrNull()
    }

    private fun validateInterval(ctx: CliContext): Long {
        val intervalMs = DurationParser.parseMillis(intervalRaw)
        requireUsage(intervalMs >= ctx.deps.minPollIntervalMillis) {
            "Poll interval '$intervalRaw' is below the safe minimum of ${DurationParser.formatMillis(ctx.deps.minPollIntervalMillis)} (API-03)"
        }
        return intervalMs
    }

    private fun watchSingleRun(
        ctx: CliContext,
        rawRunId: String,
        timing: WatchTiming,
    ): RunWatchJson {
        val input = ctx.resolveRunInput(rawRunId)
        val target =
            WatchedTarget(
                jenkinsJobPath = input.jenkinsJobPath,
                jobDisplayName = input.jobDisplayName,
                child = input.runId.child,
                currentRef = input.runId.ref,
                configuredJobAlias = input.configuredJob?.alias,
            )
        // IO-04: validate single-run `--save` target before polling starts (exit 10 on unusable/foreign target).
        precheckSingleRunSaveTarget(target)

        return ctx.openClient(input.profile).use { client ->
            runBlocking { pollTargets(ctx, client, input.profile, listOf(target), timing, multiRunLayout = false) }
        }
    }

    /** Watches the newest run of the job or branch, reporting it at once if it has already finished (`COMMANDS-12`). */
    private fun watchLatest(
        ctx: CliContext,
        profile: ResolvedProfileConfig,
        jobTarget: JobTarget,
        timing: WatchTiming,
    ): RunWatchJson =
        ctx.openClient(profile).use { client ->
            runBlocking {
                val runs = RunDiscovery.collectRunsForJob(client, profile, jobTarget.query(limit = 1))
                val latest = RunDiscovery.sortNewestFirst(runs).firstOrNull() ?: return@runBlocking nothingToWatch(profile)
                val target = WatchedTarget.of(profile, latest)
                precheckSingleRunSaveTarget(target)
                notice(ctx, "Watching ${latest.runId}")
                pollTargets(ctx, client, profile, listOf(target), timing, multiRunLayout = false)
            }
        }

    /** Watches until `--timeout` or an interrupt, printing results as builds finish (`COMMANDS-12`). */
    private fun followJob(
        ctx: CliContext,
        profile: ResolvedProfileConfig,
        jobTarget: JobTarget,
        timing: WatchTiming,
    ): ExitCode {
        saveDir?.let { ArchiveOutcomeReporter.validateMultiRunSaveRoot(Path.of(it)) }
        return ctx.openClient(profile).use { client ->
            runBlocking {
                withNotificationDispatcher(ctx, timing.notifyMode) { dispatcher ->
                    RunFollower(
                        client = client,
                        profile = profile,
                        target = jobTarget,
                        poller = poller(ctx, client, profile),
                        onErr = { echo(it, err = true) },
                        onResults = { if (ctx.global.json) echoMachine(encodeFollowedResults(profile, it)) },
                    ).follow(
                        options =
                            WatchPollOptions(
                                intervalMs = timing.intervalMs,
                                deadlineMs = timing.deadlineMs,
                                saveRoot = saveDir?.let { Path.of(it) },
                                multiRunLayout = true,
                                onPassEvents = dispatcher?.let { d -> d::submitPass },
                            ),
                        onStarted = { active ->
                            notice(ctx, "Following ${jobTarget.label} ($active active). Press Ctrl+C to stop.")
                        },
                    )
                }
            }
        }
    }

    // CLI-02: one compact object per polling pass that finished a build, like `status --watch --json`.
    private fun encodeFollowedResults(
        profile: ResolvedProfileConfig,
        results: List<WatchResultEntryJson>,
    ): String =
        JsonCodec.encode(
            RunWatchJson.serializer(),
            RunWatchJson(
                profile = profile.name,
                exitCode = ExitCode.highestSeverity(results.map { ExitCode.fromCode(it.exitCode) }).code,
                results = results,
            ),
            pretty = false,
        )

    private fun watchAllMine(
        ctx: CliContext,
        profile: ResolvedProfileConfig,
        timing: WatchTiming,
    ): RunWatchJson {
        // IO-04: validate multi-run `--save` root before polling starts (refuse symlinks or non-directory paths).
        saveDir?.let { ArchiveOutcomeReporter.validateMultiRunSaveRoot(Path.of(it)) }
        val gitContext = ctx.gitContext()
        ctx.emitUpstreamWarningIfNeeded(this)
        val inferredJob = ContextResolver.resolveJob(profile, gitContext = gitContext)

        return ctx.openClient(profile).use { client ->
            runBlocking {
                val warnings = WarningLog(ctx::warn)
                val snapshot = RunDiscovery.collectAllConfiguredSnapshot(client, profile, onWarning = warnings::warn)
                val mineActive =
                    RunDiscovery.filterMine(
                        allRuns = snapshot.runs,
                        profile = profile,
                        targetJobDisplayName = inferredJob?.displayName,
                        targetBranch = gitContext?.localBranch,
                        changeRequestChildrenByJobAndBranch = snapshot.changeRequestChildrenByJobAndBranch,
                    ).filter { it.status.isActive }

                if (mineActive.isEmpty()) {
                    return@runBlocking nothingToWatch(profile).copy(warnings = warnings.messages)
                }

                val targets = mineActive.map { active -> WatchedTarget.of(profile, active) }
                saveDir?.let { precheckMultiRunSaveTargets(Path.of(it), targets) }
                pollTargets(ctx, client, profile, targets, timing, multiRunLayout = true)
                    .copy(warnings = warnings.messages)
            }
        }
    }

    private suspend fun pollTargets(
        ctx: CliContext,
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        targets: List<WatchedTarget>,
        timing: WatchTiming,
        multiRunLayout: Boolean,
    ): RunWatchJson =
        withNotificationDispatcher(ctx, timing.notifyMode) { dispatcher ->
            poller(ctx, client, profile).pollTargetsSharedLoop(
                targets = targets,
                intervalMs = timing.intervalMs,
                deadlineMs = timing.deadlineMs,
                saveRoot = saveDir?.let { Path.of(it) },
                multiRunLayout = multiRunLayout,
                onPassEvents = dispatcher?.let { d -> d::submitPass },
            )
        }

    private fun poller(
        ctx: CliContext,
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
    ): RunPoller =
        RunPoller(
            ctx = ctx,
            client = client,
            profile = profile,
            onInfo = { echoStyled(it) },
            onErr = { echo(it, err = true) },
        )

    private fun nothingToWatch(profile: ResolvedProfileConfig): RunWatchJson =
        RunWatchJson(profile = profile.name, exitCode = ExitCode.NOTHING_TO_WATCH.code, results = emptyList())

    /** Says what was picked on the user's behalf; stderr keeps stdout limited to results. */
    private fun notice(
        ctx: CliContext,
        text: String,
    ) {
        if (!ctx.global.quiet) echo(TerminalSanitizer.sanitizeCell(text), err = true)
    }

    private suspend fun <T> withNotificationDispatcher(
        ctx: CliContext,
        notifyMode: NotifyMode?,
        block: suspend (WatchNotificationDispatcher?) -> T,
    ): T {
        if (notifyMode == null) return block(null)
        val dispatcher =
            WatchNotificationDispatcher(
                mode = notifyMode,
                notifierFactory = ctx.deps.desktopNotifierFactory,
                onWarning = { msg -> echo(msg, err = true) },
                attemptTimeoutMillis = ctx.deps.notificationAttemptTimeoutMillis,
                drainTimeoutMillis = ctx.deps.notificationDrainTimeoutMillis,
            )
        var cancelled = false
        return try {
            block(dispatcher)
        } catch (e: CancellationException) {
            cancelled = true
            dispatcher.cancelImmediately()
            throw e
        } catch (e: InterruptedException) {
            cancelled = true
            dispatcher.cancelImmediately()
            throw e
        } finally {
            if (!cancelled) {
                dispatcher.close()
            }
        }
    }

    private fun precheckSingleRunSaveTarget(target: WatchedTarget) {
        val rawDir = saveDir ?: return
        val expectedRunId = if (target.currentRef is RunRef.BuildNumber) target.canonicalRunId() else null
        RunArchiver.checkSaveTarget(Path.of(rawDir), expectedRunId = expectedRunId)
    }

    private fun precheckMultiRunSaveTargets(
        root: Path,
        targets: List<WatchedTarget>,
    ) {
        for (target in targets) {
            val ref = target.currentRef as? RunRef.BuildNumber ?: continue
            val dest = root.resolve(Slugger.runDirectoryName(target.jobDisplayName, target.child, ref.number))
            RunArchiver.checkSaveTarget(dest, expectedRunId = target.canonicalRunId())
        }
    }

    private fun render(
        ctx: CliContext,
        outcome: RunWatchJson,
    ): Int {
        when {
            ctx.global.json -> echoMachine(JsonCodec.encode(RunWatchJson.serializer(), outcome))
            outcome.results.isEmpty() && !ctx.global.quiet -> echo("Nothing active to watch.")
            else -> Unit // Non-JSON entries were already streamed immediately as each run completed.
        }
        return outcome.exitCode
    }

    private data class WatchTiming(
        val notifyMode: NotifyMode?,
        val intervalMs: Long,
        val deadlineMs: Long?,
    )
}

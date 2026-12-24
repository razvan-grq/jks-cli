package io.jnkscli.cli

import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import io.jnkscli.core.config.ResolvedProfileConfig
import io.jnkscli.core.io.JsonCodec
import io.jnkscli.core.model.JnksException
import io.jnkscli.core.model.RunStatus
import io.jnkscli.core.model.RunSummary
import io.jnkscli.core.model.RuntimeJnksException
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.requireUsage
import io.jnkscli.core.text.displayMessage
import io.jnkscli.core.text.nullIfBlank
import io.jnkscli.jenkins.JenkinsClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Snapshot and optional refresh view of the selected profile's active runs and recent failures
 * (`COMMANDS-11`). Available in both read-only and full editions.
 */
@Spec("COMMANDS-11", "COMMANDS-07", "API-03", "CLI-01", "CLI-02", "CLI-06", "CLI-07")
class StatusCommand : JnksSubcommand(name = "status") {
    private val watchFlag by option("--watch", help = "Continuously refresh status snapshot").flag()
    private val intervalRaw by option("--interval", help = "Refresh interval for --watch (default 10s)").default("10s")
    private val jobFlag by option("-j", "--job", help = "Show only this job (alias, Jenkins path or link)")
    private val branchFlag by option("-b", "--branch", help = BRANCH_OPTION_HELP)
    private val allFlag by option("--all", help = "Show all recent runs, including successful ones").flag()
    private val limit by option("--limit", help = "Maximum recent failures, or runs with --all, to show (1..50)").int().default(DEFAULT_FAILURE_LIMIT)

    override fun run() {
        val ctx = effectiveContext()
        val intervalMs = validateOptions(ctx)
        val selection = ctx.selectJob(job = jobFlag, branch = branchFlag)
        val profile = selection.profile
        val scope = StatusScope(profile, JobTarget.of(selection))

        if (scope.isEmpty) {
            renderSnapshot(
                ctx,
                scope,
                StatusSnapshotJson(profile = profile.name, url = profile.url, capturedAtMillis = ctx.deps.nowMillis()),
            )
            return
        }

        ctx.openClient(profile).use { client ->
            runWithInterruptExit {
                runBlocking {
                    val first = fetchSnapshot(ctx, client, scope)
                    renderSnapshot(ctx, scope, first)
                    if (!watchFlag) return@runBlocking
                    runWatchLoop(ctx, client, scope, intervalMs, first)
                }
            }
        }
    }

    private fun runWithInterruptExit(block: () -> Unit) {
        try {
            block()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ProgramResult(EXIT_INTERRUPTED)
        } catch (e: CancellationException) {
            if (hasInterruptedCause(e)) {
                Thread.currentThread().interrupt()
            }
            throw ProgramResult(EXIT_INTERRUPTED)
        }
    }

    private fun hasInterruptedCause(error: Throwable): Boolean {
        var current: Throwable? = error.cause
        while (current != null) {
            if (current is InterruptedException) return true
            current = current.cause
        }
        return false
    }

    private fun validateOptions(ctx: CliContext): Long {
        JobTarget.requireJobForBranch(jobFlag, branchFlag)
        requireUsage(limit in 1..MAX_FAILURE_LIMIT) {
            "--limit must be between 1 and $MAX_FAILURE_LIMIT, got $limit"
        }
        val intervalMs = DurationParser.parseMillis(intervalRaw)
        requireUsage(intervalMs >= ctx.deps.minPollIntervalMillis) {
            "Refresh interval '$intervalRaw' is below the safe minimum of ${DurationParser.formatMillis(ctx.deps.minPollIntervalMillis)} (API-03)"
        }
        return intervalMs
    }

    private suspend fun runWatchLoop(
        ctx: CliContext,
        client: JenkinsClient,
        scope: StatusScope,
        intervalMs: Long,
        initial: StatusSnapshotJson,
    ) {
        var lastSnapshot = initial
        while (true) {
            ctx.deps.sleepMillis(intervalMs)
            val next = refreshOrMarkStale(ctx, client, scope, lastSnapshot)
            lastSnapshot = next
            if (!ctx.global.json && !ctx.global.quiet) echoStyled("")
            renderSnapshot(ctx, scope, next)
        }
    }

    // COMMANDS-11, COMMANDS-07: only transient RuntimeJnksException marks STALE; auth/authz/usage errors fail immediately.
    private suspend fun refreshOrMarkStale(
        ctx: CliContext,
        client: JenkinsClient,
        scope: StatusScope,
        lastSnapshot: StatusSnapshotJson,
    ): StatusSnapshotJson =
        try {
            fetchSnapshot(ctx, client, scope)
        } catch (e: RuntimeJnksException) {
            lastSnapshot.copy(
                stale = true,
                error = TerminalSanitizer.sanitizeCell(e.displayMessage("refresh failed")),
            )
        }

    private suspend fun fetchSnapshot(
        ctx: CliContext,
        client: JenkinsClient,
        scope: StatusScope,
    ): StatusSnapshotJson {
        val nowMillis = ctx.deps.nowMillis()
        val scanDepth = maxOf(limit, DEFAULT_SCAN_BUILDS)
        val warnings = WarningLog(ctx::warn)
        val runs =
            if (scope.target != null) {
                RunDiscovery.collectRunsForJob(client, scope.profile, scope.target.query(scanDepth))
            } else {
                RunDiscovery.collectAllConfiguredRuns(
                    client = client,
                    profile = scope.profile,
                    buildsPerJob = scanDepth,
                    includeQueue = true,
                    onWarning = warnings::warn,
                    jobErrorPolicy = JobErrorPolicy.WARN_UNLESS_ALL_FAIL,
                )
            }
        return buildSnapshotJson(StageLookup(client, scope, warnings), runs, nowMillis)
            .copy(target = scope.target?.label, warnings = warnings.messages)
    }

    private suspend fun buildSnapshotJson(
        stages: StageLookup,
        runs: List<RunSummary>,
        nowMillis: Long,
    ): StatusSnapshotJson {
        val ordered = RunDiscovery.sortNewestFirst(runs)
        val activeRuns = ordered.filter { it.status.isActive }
        val failureRuns = ordered.filter { it.status in FAILURE_STATUSES }.take(limit)
        val activeEntries = fetchActiveEntriesConcurrently(stages, activeRuns, nowMillis)
        val finishedRuns = if (allFlag) ordered.filterNot { it.status.isActive }.take(limit) else emptyList()
        return StatusSnapshotJson(
            profile = stages.profile.name,
            url = stages.profile.url,
            capturedAtMillis = nowMillis,
            active = activeEntries,
            recentFailures = failureRuns.map { toFinishedEntry(it, nowMillis) },
            recentRuns = finishedRuns.map { toFinishedEntry(it, nowMillis) },
        )
    }

    private suspend fun fetchActiveEntriesConcurrently(
        stages: StageLookup,
        activeRuns: List<RunSummary>,
        nowMillis: Long,
    ): List<StatusRunJson> {
        if (activeRuns.isEmpty()) return emptyList()
        val semaphore = Semaphore(MAX_CONCURRENT_STAGE_FETCHES)
        return coroutineScope {
            activeRuns.map { run ->
                async {
                    semaphore.withPermit {
                        toActiveEntry(stages, run, nowMillis)
                    }
                }
            }.awaitAll()
        }
    }

    private suspend fun toActiveEntry(
        stages: StageLookup,
        run: RunSummary,
        nowMillis: Long,
    ): StatusRunJson {
        val stage = stages.currentStage(run)
        val elapsedMillis =
            nonNegativeOrNull(run.timestampMillis)?.let { saturatingElapsed(nowMillis, it) }
                ?: nonNegativeOrNull(run.durationMillis)
        return StatusRunJson(
            runId = run.runId,
            status = run.status,
            stage = stage,
            elapsedMillis = elapsedMillis,
            title = run.title,
        )
    }

    private fun toFinishedEntry(
        run: RunSummary,
        nowMillis: Long,
    ): StatusRunJson {
        val started = nonNegativeOrNull(run.timestampMillis)
        val duration = nonNegativeOrNull(run.durationMillis)
        val ageMillis =
            if (started != null && duration != null) {
                saturatingElapsed(nowMillis, saturatingAdd(started, duration))
            } else {
                null
            }
        return StatusRunJson(
            runId = run.runId,
            status = run.status,
            durationMillis = duration,
            ageMillis = ageMillis,
            title = run.title,
        )
    }

    private fun nonNegativeOrNull(value: Long?): Long? = value?.takeIf { it >= 0L }

    private fun saturatingAdd(
        a: Long,
        b: Long,
    ): Long = if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b

    private fun saturatingElapsed(
        nowMillis: Long,
        instantMillis: Long,
    ): Long = if (nowMillis <= instantMillis) 0L else nowMillis - instantMillis

    private fun renderSnapshot(
        ctx: CliContext,
        scope: StatusScope,
        snapshot: StatusSnapshotJson,
    ) {
        when {
            ctx.global.json ->
                echoMachine(JsonCodec.encode(StatusSnapshotJson.serializer(), snapshot, pretty = !watchFlag))
            ctx.global.quiet -> renderQuiet(snapshot)
            else -> renderHuman(ctx, scope, snapshot)
        }
    }

    private fun renderQuiet(snapshot: StatusSnapshotJson) {
        val entries = snapshot.active + if (allFlag) snapshot.recentRuns else snapshot.recentFailures
        if (snapshot.stale && entries.isEmpty()) {
            echoMachine("STALE")
            return
        }
        val prefix = if (snapshot.stale) "STALE " else ""
        entries.forEach { entry ->
            echoMachine("$prefix${entry.runId} ${entry.status.wireName}")
        }
    }

    private fun renderHuman(
        ctx: CliContext,
        scope: StatusScope,
        snapshot: StatusSnapshotJson,
    ) {
        val clean = TerminalSanitizer::sanitizeCell
        echoStyled("Profile: ${clean(snapshot.profile)} (${clean(snapshot.url)})")
        snapshot.target?.let { echoStyled("Job: ${clean(it)}") }
        if (snapshot.stale) {
            val reason = snapshot.error?.let { ": ${clean(it)}" }.orEmpty()
            echoStyled("STALE -- last refresh failed$reason")
        }
        if (scope.isEmpty) {
            val profileName = clean(scope.profile.name)
            echoStyled(
                "No configured jobs in profile '$profileName'. " +
                    "Run 'jnks init', add entries under 'jobs:' in profiles/$profileName.yaml, or name a job with -j.",
            )
            return
        }
        val formatter = ctx.tableFormatter()
        renderActiveSection(formatter, snapshot.active)
        echoStyled("")
        if (allFlag) {
            renderFinishedSection(formatter, "Recent runs", snapshot.recentRuns)
        } else {
            renderFinishedSection(formatter, "Recent failures", snapshot.recentFailures)
        }
    }

    private fun renderActiveSection(
        formatter: AlignedTableFormatter,
        active: List<StatusRunJson>,
    ) {
        echoStyled("Active (${active.size}):")
        if (active.isEmpty()) {
            echoStyled("  No active runs.")
            return
        }
        val hasTitle = active.any { !it.title.isNullOrBlank() }
        val columns =
            buildList {
                add(TableColumn("RUN"))
                add(TableColumn("STATUS"))
                add(TableColumn("STAGE"))
                add(TableColumn("ELAPSED"))
                if (hasTitle) add(TableColumn("TITLE", truncatable = true))
            }
        val rows =
            active.map { entry ->
                buildList {
                    add(TableCell(entry.runId))
                    add(TableCell(entry.status.wireName, CellStyle.forRunStatus(entry.status)))
                    add(TableCell(entry.stage.nullIfBlank() ?: "-"))
                    add(TableCell(DurationParser.formatMillis(entry.elapsedMillis)))
                    if (hasTitle) add(TableCell(entry.title.nullIfBlank() ?: "-"))
                }
            }
        echoStyled(formatter.render(columns, rows))
    }

    private fun renderFinishedSection(
        formatter: AlignedTableFormatter,
        title: String,
        finished: List<StatusRunJson>,
    ) {
        echoStyled("$title (${finished.size}):")
        if (finished.isEmpty()) {
            echoStyled("  No ${title.lowercase()}.")
            return
        }
        val hasTitle = finished.any { !it.title.isNullOrBlank() }
        val columns =
            buildList {
                add(TableColumn("RUN"))
                add(TableColumn("STATUS"))
                add(TableColumn("DURATION"))
                add(TableColumn("AGE"))
                if (hasTitle) add(TableColumn("TITLE", truncatable = true))
            }
        val rows =
            finished.map { entry ->
                buildList {
                    add(TableCell(entry.runId))
                    add(TableCell(entry.status.wireName, CellStyle.forRunStatus(entry.status)))
                    add(TableCell(DurationParser.formatMillis(entry.durationMillis)))
                    add(TableCell(entry.ageMillis?.let { "${DurationParser.formatMillis(it)} ago" } ?: "-"))
                    if (hasTitle) add(TableCell(entry.title.nullIfBlank() ?: "-"))
                }
            }
        echoStyled(formatter.render(columns, rows))
    }

    /** What the dashboard covers: every configured job, or only [target]. */
    private class StatusScope(
        val profile: ResolvedProfileConfig,
        val target: JobTarget?,
    ) {
        val isEmpty: Boolean
            get() = target == null && profile.jobs.isEmpty()
    }

    private class StageLookup(
        private val client: JenkinsClient,
        private val scope: StatusScope,
        private val warnings: WarningLog,
    ) {
        val profile: ResolvedProfileConfig
            get() = scope.profile

        /** On the dashboard, one unreadable stage must not hide the other jobs; a single requested job still fails. */
        suspend fun currentStage(run: RunSummary): String? =
            try {
                fetchStage(run)
            } catch (e: JnksException) {
                if (scope.target != null || !e.isIsolatedJobError()) throw e
                warnings.warn("Warning: current stage of '${run.runId}' unavailable: ${TerminalSanitizer.sanitizeCell(e.message)}")
                null
            }

        private suspend fun fetchStage(run: RunSummary): String? {
            if (run.status != RunStatus.RUNNING) return null
            val buildNumber = run.number ?: return null
            val wfApi = client.getWfApiDescribe(profile.fullPathForJobRef(run.job), run.child, buildNumber) ?: return null
            val active = wfApi.stages.lastOrNull { it.status.uppercase() in ACTIVE_STAGE_STATUSES }
            return (active ?: wfApi.stages.lastOrNull())?.name
        }
    }

    private companion object {
        const val DEFAULT_FAILURE_LIMIT: Int = 5
        const val MAX_FAILURE_LIMIT: Int = 50
        const val DEFAULT_SCAN_BUILDS: Int = 10
        const val MAX_CONCURRENT_STAGE_FETCHES: Int = 4
        const val EXIT_INTERRUPTED: Int = 130
        val FAILURE_STATUSES: Set<RunStatus> = setOf(RunStatus.FAILURE, RunStatus.UNSTABLE, RunStatus.ABORTED)
        val ACTIVE_STAGE_STATUSES: Set<String> = setOf("IN_PROGRESS", "PAUSED_PENDING_INPUT")
    }
}

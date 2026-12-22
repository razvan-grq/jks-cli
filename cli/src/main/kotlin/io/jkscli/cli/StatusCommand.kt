package io.jkscli.cli

import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import io.jkscli.core.config.ResolvedProfileConfig
import io.jkscli.core.io.JsonCodec
import io.jkscli.core.model.RunStatus
import io.jkscli.core.model.RunSummary
import io.jkscli.core.model.RuntimeJksException
import io.jkscli.core.model.Spec
import io.jkscli.core.model.requireUsage
import io.jkscli.core.text.displayMessage
import io.jkscli.core.text.nullIfBlank
import io.jkscli.jenkins.JenkinsClient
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
class StatusCommand : JksSubcommand(name = "status") {
    private val watchFlag by option("--watch", help = "Continuously refresh status snapshot").flag()
    private val intervalRaw by option("--interval", help = "Refresh interval for --watch (default 10s)").default("10s")
    private val limit by option("--limit", help = "Maximum recent failures to show (1..50)").int().default(DEFAULT_FAILURE_LIMIT)

    override fun run() {
        val ctx = effectiveContext()
        val intervalMs = validateOptions(ctx)
        val profile = ctx.resolveProfile()

        if (profile.jobs.isEmpty()) {
            renderSnapshot(
                ctx,
                profile,
                StatusSnapshotJson(profile = profile.name, url = profile.url, capturedAtMillis = ctx.deps.nowMillis()),
            )
            return
        }

        ctx.openClient(profile).use { client ->
            runWithInterruptExit {
                runBlocking {
                    val first = fetchSnapshot(ctx, client, profile)
                    renderSnapshot(ctx, profile, first)
                    if (!watchFlag) return@runBlocking
                    runWatchLoop(ctx, client, profile, intervalMs, first)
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
        profile: ResolvedProfileConfig,
        intervalMs: Long,
        initial: StatusSnapshotJson,
    ) {
        var lastSnapshot = initial
        while (true) {
            ctx.deps.sleepMillis(intervalMs)
            val next = refreshOrMarkStale(ctx, client, profile, lastSnapshot)
            lastSnapshot = next
            if (!ctx.global.json && !ctx.global.quiet) echoStyled("")
            renderSnapshot(ctx, profile, next)
        }
    }

    // COMMANDS-11, COMMANDS-07: only transient RuntimeJksException marks STALE; auth/authz/usage errors fail immediately.
    private suspend fun refreshOrMarkStale(
        ctx: CliContext,
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        lastSnapshot: StatusSnapshotJson,
    ): StatusSnapshotJson =
        try {
            fetchSnapshot(ctx, client, profile)
        } catch (e: RuntimeJksException) {
            lastSnapshot.copy(
                stale = true,
                error = TerminalSanitizer.sanitizeCell(e.displayMessage("refresh failed")),
            )
        }

    private suspend fun fetchSnapshot(
        ctx: CliContext,
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
    ): StatusSnapshotJson {
        val nowMillis = ctx.deps.nowMillis()
        val scanDepth = maxOf(limit, DEFAULT_SCAN_BUILDS)
        val warnings = WarningLog(ctx::warn)
        val collected =
            RunDiscovery.collectAllConfiguredSnapshot(
                client = client,
                profile = profile,
                buildsPerJob = scanDepth,
                includeQueue = true,
                onWarning = warnings::warn,
            )
        return buildSnapshotJson(client, profile, collected.runs, nowMillis).copy(warnings = warnings.messages)
    }

    private suspend fun buildSnapshotJson(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        runs: List<RunSummary>,
        nowMillis: Long,
    ): StatusSnapshotJson {
        val ordered = RunDiscovery.sortNewestFirst(runs)
        val activeRuns = ordered.filter { it.status.isActive }
        val failureRuns = ordered.filter { it.status in FAILURE_STATUSES }.take(limit)
        val activeEntries = fetchActiveEntriesConcurrently(client, profile, activeRuns, nowMillis)
        val failureEntries = failureRuns.map { toFailureEntry(it, nowMillis) }
        return StatusSnapshotJson(
            profile = profile.name,
            url = profile.url,
            capturedAtMillis = nowMillis,
            active = activeEntries,
            recentFailures = failureEntries,
        )
    }

    private suspend fun fetchActiveEntriesConcurrently(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        activeRuns: List<RunSummary>,
        nowMillis: Long,
    ): List<StatusRunJson> {
        if (activeRuns.isEmpty()) return emptyList()
        val semaphore = Semaphore(MAX_CONCURRENT_STAGE_FETCHES)
        return coroutineScope {
            activeRuns.map { run ->
                async {
                    semaphore.withPermit {
                        toActiveEntry(client, profile, run, nowMillis)
                    }
                }
            }.awaitAll()
        }
    }

    private suspend fun toActiveEntry(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        run: RunSummary,
        nowMillis: Long,
    ): StatusRunJson {
        val stage = fetchCurrentStage(client, profile, run)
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

    private suspend fun fetchCurrentStage(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        run: RunSummary,
    ): String? {
        if (run.status != RunStatus.RUNNING) return null
        val buildNumber = run.number ?: return null
        val jenkinsPath = profile.fullPathForJobRef(run.job)
        val wfApi = client.getWfApiDescribe(jenkinsPath, run.child, buildNumber) ?: return null
        val active = wfApi.stages.lastOrNull { it.status.uppercase() in ACTIVE_STAGE_STATUSES }
        return (active ?: wfApi.stages.lastOrNull())?.name
    }

    private fun toFailureEntry(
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
        profile: ResolvedProfileConfig,
        snapshot: StatusSnapshotJson,
    ) {
        when {
            ctx.global.json ->
                echoMachine(JsonCodec.encode(StatusSnapshotJson.serializer(), snapshot, pretty = !watchFlag))
            ctx.global.quiet -> renderQuiet(snapshot)
            else -> renderHuman(ctx, profile, snapshot)
        }
    }

    private fun renderQuiet(snapshot: StatusSnapshotJson) {
        val entries = snapshot.active + snapshot.recentFailures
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
        profile: ResolvedProfileConfig,
        snapshot: StatusSnapshotJson,
    ) {
        val clean = TerminalSanitizer::sanitizeCell
        echoStyled("Profile: ${clean(snapshot.profile)} (${clean(snapshot.url)})")
        if (snapshot.stale) {
            val reason = snapshot.error?.let { ": ${clean(it)}" }.orEmpty()
            echoStyled("STALE -- last refresh failed$reason")
        }
        if (profile.jobs.isEmpty()) {
            echoStyled(
                "No configured jobs in profile '${clean(profile.name)}'. " +
                    "Run 'jks init' or add entries under 'jobs:' in profiles/${clean(profile.name)}.yaml.",
            )
            return
        }
        val formatter = ctx.tableFormatter()
        renderActiveSection(formatter, snapshot.active)
        echoStyled("")
        renderFailuresSection(formatter, snapshot.recentFailures)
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

    private fun renderFailuresSection(
        formatter: AlignedTableFormatter,
        failures: List<StatusRunJson>,
    ) {
        echoStyled("Recent failures (${failures.size}):")
        if (failures.isEmpty()) {
            echoStyled("  No recent failures.")
            return
        }
        val hasTitle = failures.any { !it.title.isNullOrBlank() }
        val columns =
            buildList {
                add(TableColumn("RUN"))
                add(TableColumn("STATUS"))
                add(TableColumn("DURATION"))
                add(TableColumn("AGE"))
                if (hasTitle) add(TableColumn("TITLE", truncatable = true))
            }
        val rows =
            failures.map { entry ->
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

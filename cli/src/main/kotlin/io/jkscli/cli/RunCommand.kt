package io.jkscli.cli

import com.github.ajalt.clikt.core.NoOpCliktCommand
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import io.jkscli.core.config.ContextResolver
import io.jkscli.core.config.ResolvedJobTarget
import io.jkscli.core.config.ResolvedProfileConfig
import io.jkscli.core.io.JsonCodec
import io.jkscli.core.model.CauseKind
import io.jkscli.core.model.GitContext
import io.jkscli.core.model.NodeWaitAnalysis
import io.jkscli.core.model.NotFoundException
import io.jkscli.core.model.RunRef
import io.jkscli.core.model.RunStatus
import io.jkscli.core.model.RunSummary
import io.jkscli.core.model.Spec
import io.jkscli.core.model.TimestampWaitParser
import io.jkscli.core.model.UsageException
import io.jkscli.jenkins.JenkinsClient
import kotlinx.coroutines.runBlocking

internal const val RUN_ID_ARG_HELP: String = "Run identifier"
private const val MAX_LIST_LIMIT: Int = 500

internal fun requireBuildNumber(
    input: ResolvedRunInput,
    queuedErrorMessage: String,
): Int =
    (input.runId.ref as? RunRef.BuildNumber)?.number
        ?: throw UsageException(queuedErrorMessage)

class RunCommand : NoOpCliktCommand(name = "run") {
    init {
        subcommands(
            RunListCommand(),
            RunViewCommand(),
            RunWatchCommand(),
            RunLogCommand(),
            RunParamsCommand(),
            RunArtifactsCommand(),
            RunDownloadCommand(),
            RunSaveCommand(),
            RunStartCommand(),
        )
    }
}

@Spec("COMMANDS-01", "COMMANDS-02", "COMMANDS-07", "CLI-06", "CLI-07")
class RunListCommand : JksSubcommand(name = "list") {
    private val jobFlag by option("-j", "--job", help = "Job alias or Jenkins path")
    private val branchFlag by option("-b", "--branch", help = "Branch or child job name")
    private val mineFlag by option("--mine", help = "List runs associated with you (and linked downstream runs)").flag()
    private val allFlag by option("--all", help = "List runs across all branches of the target job").flag()
    private val statusFilter by option("--status", help = "Filter by status (queued|running|success|failure|unstable|aborted|not_built)")
    private val limit by option("--limit", help = "Maximum number of runs to return").int().default(20)

    override fun run() {
        val ctx = effectiveContext()
        validateFlags()
        val expectedStatus = statusFilter?.let { RunStatus.parse(it) }
        val profile = ctx.resolveProfile()
        val gitContext = ctx.gitContext()
        if (branchFlag == null && !allFlag) {
            ctx.emitUpstreamWarningIfNeeded(this)
        }

        // COMMANDS-01: always resolve repo-mapped job even with `--mine` so webhook-triggered runs on the
        // current branch are included identically to `run watch`.
        val resolvedJob = ContextResolver.resolveJob(profile, explicitJob = jobFlag, gitContext = gitContext)

        val runs =
            ctx.openClient(profile).use { client ->
                runBlocking {
                    val fetched = fetchRuns(ctx, client, profile, resolvedJob, gitContext)
                    val filtered = expectedStatus?.let { s -> fetched.filter { it.status == s } } ?: fetched
                    RunDiscovery.sortNewestFirst(filtered).take(limit)
                }
            }

        renderRuns(ctx, profile, runs)
    }

    private fun validateFlags() {
        if (mineFlag && allFlag) {
            throw UsageException("Cannot combine --mine and --all")
        }
        if (limit !in 1..MAX_LIST_LIMIT) {
            throw UsageException("--limit must be between 1 and $MAX_LIST_LIMIT, got $limit")
        }
    }

    private suspend fun fetchRuns(
        ctx: CliContext,
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        resolvedJob: ResolvedJobTarget?,
        gitContext: GitContext?,
    ): List<RunSummary> =
        when {
            allFlag -> fetchAllBranchRuns(client, profile, resolvedJob)
            mineFlag || resolvedJob == null -> fetchMineRuns(ctx, client, profile, resolvedJob, gitContext)
            else -> fetchDefaultTargetRuns(ctx, client, profile, resolvedJob, gitContext)
        }

    private suspend fun fetchAllBranchRuns(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        resolvedJob: ResolvedJobTarget?,
    ): List<RunSummary> {
        val target =
            resolvedJob
                ?: throw UsageException(
                    "--all requires a target job (pass -j/--job or run inside a mapped git repository)",
                )
        return RunDiscovery.collectRunsForJob(
            client = client,
            profile = profile,
            jenkinsJobPath = target.jenkinsPath,
            jobDisplayName = target.displayName,
            branch = null,
            limit = limit,
            allowNotFound = false,
        )
    }

    private suspend fun fetchMineRuns(
        ctx: CliContext,
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        resolvedJob: ResolvedJobTarget?,
        gitContext: GitContext?,
    ): List<RunSummary> {
        val snapshot =
            RunDiscovery.collectAllConfiguredSnapshot(
                client = client,
                profile = profile,
                buildsPerJob = limit,
                onWarning = ctx::warn,
            )
        val inferredBranch = branchFlag ?: gitContext?.localBranch
        return RunDiscovery.filterMine(
            allRuns = snapshot.runs,
            profile = profile,
            targetJobDisplayName = resolvedJob?.displayName,
            targetBranch = inferredBranch,
            changeRequestChildrenByJobAndBranch = snapshot.changeRequestChildrenByJobAndBranch,
        )
    }

    private suspend fun fetchDefaultTargetRuns(
        ctx: CliContext,
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        resolvedJob: ResolvedJobTarget,
        gitContext: GitContext?,
    ): List<RunSummary> {
        val targetBranch = branchFlag ?: gitContext?.localBranch
        val targetRuns =
            RunDiscovery.collectRunsForJob(
                client = client,
                profile = profile,
                jenkinsJobPath = resolvedJob.jenkinsPath,
                jobDisplayName = resolvedJob.displayName,
                branch = targetBranch,
                limit = limit,
                allowNotFound = jobFlag == null && branchFlag == null,
            )
        if (targetRuns.isEmpty()) return emptyList()

        // COMMANDS-01: deduplicate target runs against configured jobs before linking downstream references.
        val allConfigured =
            RunDiscovery.collectAllConfiguredRuns(
                client = client,
                profile = profile,
                buildsPerJob = limit,
                onWarning = ctx::warn,
            )
        val deduped = LinkedHashMap<String, RunSummary>()
        targetRuns.forEach { deduped[it.runId] = it }
        allConfigured.forEach { deduped.putIfAbsent(it.runId, it) }

        val targetIds = targetRuns.map { it.runId }.toSet()
        return RunDiscovery.attachDownstreamRefs(deduped.values.toList(), profile)
            .filter { it.runId in targetIds }
    }

    private fun renderRuns(
        ctx: CliContext,
        profile: ResolvedProfileConfig,
        runs: List<RunSummary>,
    ) {
        when {
            ctx.global.json ->
                echoMachine(JsonCodec.encode(RunListJson.serializer(), RunListJson(profile = profile.name, runs = runs)))

            ctx.global.quiet -> runs.forEach { echoMachine(it.runId) }

            runs.isEmpty() -> {
                // COMMANDS-02: bare `run list` on a profile with no configured `jobs:` prints an actionable hint.
                if (profile.jobs.isEmpty() && jobFlag == null) {
                    echo(
                        "No runs found. Profile '${profile.name}' has no configured jobs — " +
                            "try '-j <jenkins-path> --all', run 'jks job list', or configure 'jobs:' in profiles/${profile.name}.yaml.",
                    )
                } else {
                    echo("No runs found.")
                }
            }

            else -> renderHumanTable(ctx, runs)
        }
    }

    private fun renderHumanTable(
        ctx: CliContext,
        runs: List<RunSummary>,
    ) {
        val hasTitle = runs.any { !it.title.isNullOrBlank() }
        val hasDownstream = runs.any { it.downstream.isNotEmpty() }
        val columns =
            buildList {
                add(TableColumn("RUN"))
                add(TableColumn("STATUS"))
                add(TableColumn("DURATION"))
                add(TableColumn("CAUSE", truncatable = !hasTitle))
                if (hasTitle) add(TableColumn("TITLE", truncatable = true))
                if (hasDownstream) add(TableColumn("DOWNSTREAM"))
            }
        val rows = runs.map { toRunRow(it, hasTitle, hasDownstream) }
        echoStyled(ctx.tableFormatter().render(columns, rows))
    }

    private fun toRunRow(
        run: RunSummary,
        hasTitle: Boolean,
        hasDownstream: Boolean,
    ): List<TableCell> =
        buildList {
            add(TableCell(run.runId))
            add(TableCell(run.status.wireName, CellStyle.forRunStatus(run.status)))
            add(TableCell(DurationParser.formatMillis(run.durationMillis)))
            add(TableCell(formatShortCause(run)))
            if (hasTitle) add(TableCell(run.title ?: "-"))
            if (hasDownstream) {
                val ds =
                    if (run.downstream.isNotEmpty()) {
                        run.downstream.joinToString(", ") { "${it.runId}:${it.status.wireName}" }
                    } else {
                        "-"
                    }
                add(TableCell(ds, CellStyle.MUTED))
            }
        }

    private fun formatShortCause(run: RunSummary): String {
        val first = run.causes.firstOrNull() ?: return "-"
        return when (first.kind) {
            CauseKind.USER -> "user:${first.userId ?: first.userName ?: "unknown"}"
            CauseKind.UPSTREAM -> "upstream:${first.upstreamProject}#${first.upstreamBuild}"
            else -> first.shortDescription ?: first.kind.name.lowercase()
        }
    }
}

@Spec("COMMANDS-04", "COMMANDS-03", "COMMANDS-05", "COMMANDS-07", "CLI-06")
class RunViewCommand : JksSubcommand(name = "view") {
    private val runArg by argument(name = "run", help = "$RUN_ID_ARG_HELP (e.g. service-a:main#14 or service-a#q7)")

    override fun run() {
        val ctx = effectiveContext()
        val input = ctx.resolveRunInput(runArg)

        val view =
            ctx.openClient(input.profile).use { client ->
                runBlocking {
                    when (val ref = input.runId.ref) {
                        is RunRef.QueueId -> fetchQueueView(client, input, ref.id)
                        is RunRef.BuildNumber -> fetchBuildView(ctx, client, input, ref.number)
                    }
                }
            }

        renderView(ctx, view)
    }

    private suspend fun fetchQueueView(
        client: JenkinsClient,
        input: ResolvedRunInput,
        queueId: Long,
    ): RunViewJson {
        val item = client.getQueueItem(queueId)
        RunDiscovery.verifyQueueItemMatchesJob(
            item = item,
            jenkinsJobPath = input.jenkinsJobPath,
            child = input.runId.child,
            baseUrl = client.config.normalizedBaseUrl,
        )
        val status =
            when {
                item.cancelled -> RunStatus.ABORTED
                item.executableNumber != null -> RunStatus.RUNNING
                else -> RunStatus.QUEUED
            }
        return RunViewJson(
            profile = input.profile.name,
            runId = input.runId.withoutProfile().canonical(),
            status = status,
            url = item.executableUrl ?: item.jobUrl,
            timestampMillis = item.inQueueSinceMillis,
            causes = item.causes,
            queueItem = item,
        )
    }

    private suspend fun fetchBuildView(
        ctx: CliContext,
        client: JenkinsClient,
        input: ResolvedRunInput,
        buildNumber: Int,
    ): RunViewJson {
        val details =
            client.getRun(
                jenkinsJobPath = input.jenkinsJobPath,
                child = input.runId.child,
                buildNumber = buildNumber,
                profileName = input.profile.name,
                jobDisplayName = input.jobDisplayName,
            )

        val wfApi = client.getWfApiDescribe(input.jenkinsJobPath, input.runId.child, buildNumber)
        if (wfApi == null && !ctx.global.quiet) {
            echo("Warning: Stage View API (wfapi) unavailable (HTTP 404); stage summary omitted.", err = true)
        }

        val waitAnalysis = resolveNodeWait(client, input, buildNumber)
        val stages =
            wfApi?.stages.orEmpty().map { st ->
                st.copy(nodeWaitMillis = waitAnalysis.stageWaitMillis[st.name])
            }
        val testReport = client.getTestReport(input.jenkinsJobPath, input.runId.child, buildNumber)?.summary
        val downstream =
            RunDiscovery.discoverDownstream(
                client = client,
                profile = input.profile,
                parentJobPath = input.jenkinsJobPath,
                parentChild = input.runId.child,
                parentNumber = buildNumber,
            ).map { it.ref }

        return RunViewJson(
            profile = input.profile.name,
            runId = details.summary.runId,
            status = details.summary.status,
            url = details.summary.url,
            timestampMillis = details.summary.timestampMillis,
            durationMillis = details.summary.durationMillis,
            totalNodeWaitMillis = waitAnalysis.totalWaitMillis,
            unscopedNodeWaitMillis = waitAnalysis.unscopedWaitMillis,
            causes = details.summary.causes,
            stages = stages,
            testReport = testReport,
            downstream = downstream,
        )
    }

    private suspend fun resolveNodeWait(
        client: JenkinsClient,
        input: ResolvedRunInput,
        buildNumber: Int,
    ): NodeWaitAnalysis {
        // COMMANDS-07: only degrade on 404; never swallow auth/forbidden/server failures.
        val consoleText =
            try {
                client.getConsoleText(input.jenkinsJobPath, input.runId.child, buildNumber)
            } catch (_: NotFoundException) {
                ""
            }
        val rawWait = TimestampWaitParser.parse(consoleText)
        if (rawWait.hasTimestamps) return rawWait

        val tsConsole = client.getTimestampedConsole(input.jenkinsJobPath, input.runId.child, buildNumber)
        return if (!tsConsole.isNullOrBlank()) TimestampWaitParser.parse(tsConsole) else rawWait
    }

    private fun renderView(
        ctx: CliContext,
        view: RunViewJson,
    ) {
        when {
            ctx.global.json -> echoMachine(JsonCodec.encode(RunViewJson.serializer(), view))
            ctx.global.quiet -> echoMachine("${view.runId} ${view.status.wireName}")
            else -> renderHumanView(view)
        }
    }

    private fun renderHumanView(view: RunViewJson) {
        val clean = TerminalSanitizer::sanitizeCell
        echo("Run:      ${clean(view.runId)} (profile: ${clean(view.profile)})")
        echo("Status:   ${view.status.wireName}")
        view.url?.let { echo("URL:      ${clean(it)}") }
        view.durationMillis?.let { echo("Duration: ${DurationParser.formatMillis(it)}") }
        view.totalNodeWaitMillis?.let { echo("NodeWait: ${DurationParser.formatMillis(it)}") }

        view.queueItem?.let { q ->
            q.why?.let { echo("QueueWhy: ${clean(it)}") }
            q.executableNumber?.let { echo("Assigned: #$it") }
            if (q.cancelled) echo("Cancelled: true")
        }

        if (view.stages.isNotEmpty()) {
            echo("Stages:")
            view.stages.forEach { st ->
                val waitText = st.nodeWaitMillis?.let { " (wait ${DurationParser.formatMillis(it)})" } ?: ""
                echo("  - ${clean(st.name)}: ${clean(st.status)} (${DurationParser.formatMillis(st.durationMillis)})$waitText")
            }
        }

        view.testReport?.let { tr ->
            echo("Tests:    ${tr.passCount} passed, ${tr.failCount} failed, ${tr.skipCount} skipped (${tr.totalCount} total)")
        }

        if (view.downstream.isNotEmpty()) {
            echo("Downstream:")
            view.downstream.forEach { ds -> echo("  - ${clean(ds.runId)}: ${ds.status.wireName}") }
        }
    }
}

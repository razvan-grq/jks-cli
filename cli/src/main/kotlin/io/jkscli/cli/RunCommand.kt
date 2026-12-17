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
import io.jkscli.core.model.RunRef
import io.jkscli.core.model.RunStatus
import io.jkscli.core.model.RunSummary
import io.jkscli.core.model.TimestampWaitParser
import io.jkscli.core.model.UsageException
import io.jkscli.jenkins.JenkinsClient
import kotlinx.coroutines.runBlocking

internal const val RUN_ID_ARG_HELP: String = "Run identifier"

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
        )
    }
}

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

        val resolvedJob =
            if (mineFlag && jobFlag == null) {
                null
            } else {
                ContextResolver.resolveJob(profile, explicitJob = jobFlag, gitContext = gitContext)
            }

        val runs =
            ctx.openClient(profile).use { client ->
                runBlocking {
                    val fetched = fetchRuns(client, profile, resolvedJob, gitContext)
                    val filtered = expectedStatus?.let { s -> fetched.filter { it.status == s } } ?: fetched
                    RunDiscovery.sortNewestFirst(filtered).take(limit)
                }
            }

        renderRuns(ctx, profile.name, runs)
    }

    private fun validateFlags() {
        if (mineFlag && allFlag) {
            throw UsageException("Cannot combine --mine and --all")
        }
        if (limit <= 0) {
            throw UsageException("--limit must be a positive integer, got $limit")
        }
    }

    private suspend fun fetchRuns(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        resolvedJob: ResolvedJobTarget?,
        gitContext: GitContext?,
    ): List<RunSummary> =
        when {
            allFlag -> fetchAllBranchRuns(client, profile, resolvedJob)
            mineFlag || resolvedJob == null -> fetchMineRuns(client, profile, resolvedJob, gitContext)
            else -> fetchDefaultTargetRuns(client, profile, resolvedJob, gitContext)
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
        )
    }

    private suspend fun fetchMineRuns(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        resolvedJob: ResolvedJobTarget?,
        gitContext: GitContext?,
    ): List<RunSummary> {
        val all = RunDiscovery.collectAllConfiguredRuns(client, profile, buildsPerJob = limit)
        val inferredBranch = branchFlag ?: gitContext?.localBranch
        return RunDiscovery.filterMine(
            allRuns = all,
            profile = profile,
            targetJobDisplayName = resolvedJob?.displayName,
            targetBranch = inferredBranch,
        )
    }

    private suspend fun fetchDefaultTargetRuns(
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
            )
        if (targetRuns.isEmpty()) return emptyList()

        // Deduplicate target runs against configured jobs before linking downstream references (R3).
        val allConfigured = RunDiscovery.collectAllConfiguredRuns(client, profile, buildsPerJob = limit)
        val deduped = LinkedHashMap<String, RunSummary>()
        targetRuns.forEach { deduped[it.runId] = it }
        allConfigured.forEach { deduped.putIfAbsent(it.runId, it) }

        val targetIds = targetRuns.map { it.runId }.toSet()
        return RunDiscovery.attachDownstreamRefs(deduped.values.toList(), profile)
            .filter { it.runId in targetIds }
    }

    private fun renderRuns(
        ctx: CliContext,
        profileName: String,
        runs: List<RunSummary>,
    ) {
        when {
            ctx.global.json ->
                echo(JsonCodec.encode(RunListJson.serializer(), RunListJson(profile = profileName, runs = runs)))

            ctx.global.quiet -> runs.forEach { echo(it.runId) }

            runs.isEmpty() -> echo("No runs found.")

            else -> runs.forEach { echo(formatRunRow(it)) }
        }
    }

    private fun formatRunRow(run: RunSummary): String {
        val dur = DurationParser.formatMillis(run.durationMillis)
        val cause = formatShortCause(run)
        val ds =
            if (run.downstream.isNotEmpty()) {
                "  downstream=[${run.downstream.joinToString(", ") { "${it.runId}:${it.status.wireName}" }}]"
            } else {
                ""
            }
        return "${run.runId}\t${run.status.wireName}\t$dur\t$cause$ds"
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
        val consoleText =
            try {
                client.getConsoleText(input.jenkinsJobPath, input.runId.child, buildNumber)
            } catch (_: Exception) {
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
            ctx.global.json -> echo(JsonCodec.encode(RunViewJson.serializer(), view))
            ctx.global.quiet -> echo("${view.runId} ${view.status.wireName}")
            else -> renderHumanView(view)
        }
    }

    private fun renderHumanView(view: RunViewJson) {
        echo("Run:      ${view.runId} (profile: ${view.profile})")
        echo("Status:   ${view.status.wireName}")
        view.url?.let { echo("URL:      $it") }
        view.durationMillis?.let { echo("Duration: ${DurationParser.formatMillis(it)}") }
        view.totalNodeWaitMillis?.let { echo("NodeWait: ${DurationParser.formatMillis(it)}") }

        view.queueItem?.let { q ->
            q.why?.let { echo("QueueWhy: $it") }
            q.executableNumber?.let { echo("Assigned: #$it") }
            if (q.cancelled) echo("Cancelled: true")
        }

        if (view.stages.isNotEmpty()) {
            echo("Stages:")
            view.stages.forEach { st ->
                val waitText = st.nodeWaitMillis?.let { " (wait ${DurationParser.formatMillis(it)})" } ?: ""
                echo("  - ${st.name}: ${st.status} (${DurationParser.formatMillis(st.durationMillis)})$waitText")
            }
        }

        view.testReport?.let { tr ->
            echo("Tests:    ${tr.passCount} passed, ${tr.failCount} failed, ${tr.skipCount} skipped (${tr.totalCount} total)")
        }

        if (view.downstream.isNotEmpty()) {
            echo("Downstream:")
            view.downstream.forEach { ds -> echo("  - ${ds.runId}: ${ds.status.wireName}") }
        }
    }
}

package io.jnkscli.cli

import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import io.jnkscli.core.config.ContextResolver
import io.jnkscli.core.config.ResolvedJobTarget
import io.jnkscli.core.config.ResolvedProfileConfig
import io.jnkscli.core.io.JsonCodec
import io.jnkscli.core.model.CauseKind
import io.jnkscli.core.model.RunStatus
import io.jnkscli.core.model.RunSummary
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.requireNotNullUsage
import io.jnkscli.core.model.requireUsage
import io.jnkscli.jenkins.JenkinsClient
import kotlinx.coroutines.runBlocking

private const val MAX_LIST_LIMIT: Int = 500

@Spec("COMMANDS-01", "COMMANDS-02", "COMMANDS-07", "CLI-06", "CLI-07")
class RunListCommand : JnksSubcommand(name = "list") {
    private val jobFlag by option("-j", "--job", help = JOB_OPTION_HELP)
    private val branchFlag by option("-b", "--branch", help = "Branch or child job name")
    private val mineFlag by option("--mine", help = "List runs associated with you (and linked downstream runs)").flag()
    private val allFlag by option("--all", help = "List runs across all branches of the target job").flag()
    private val statusFilter by option("--status", help = "Filter by status (queued|running|success|failure|unstable|aborted|not_built)")
    private val limit by option("--limit", help = "Maximum number of runs to return").int().default(20)

    override fun run() {
        val ctx = effectiveContext()
        validateFlags()
        val expectedStatus = statusFilter?.let(RunStatus::parse)
        val selection = ctx.selectJob(job = jobFlag, branch = branchFlag)
        val profile = selection.profile
        val gitContext = ctx.gitContext()
        val namedBranch = selection.target?.child
        requireUsage(!(allFlag && selection.fromLink && namedBranch != null)) {
            "The link names the branch '$namedBranch', but --all lists every branch. Leave out --all, or use the link of the whole job."
        }
        // NAMING-04: a link shows the runs of the page it points at, so the checkout's branch does not narrow it.
        val inferBranch = namedBranch == null && !allFlag && !selection.fromLink
        if (inferBranch) {
            ctx.emitUpstreamWarningIfNeeded(this)
        }
        val branch = namedBranch ?: gitContext?.localBranch?.takeIf { inferBranch || mineFlag }

        // COMMANDS-01: always resolve repo-mapped job even with `--mine` so webhook-triggered runs on the
        // current branch are included identically to `run watch`.
        val resolvedJob = ContextResolver.resolveJob(profile, explicitJob = selection.target?.job, gitContext = gitContext)

        val warnings = WarningLog(ctx::warn)
        val runs =
            ctx.openClient(profile).use { client ->
                runBlocking {
                    val fetched = fetchRuns(warnings, client, profile, resolvedJob, branch)
                    val filtered = expectedStatus?.let { s -> fetched.filter { it.status == s } } ?: fetched
                    RunDiscovery.sortNewestFirst(filtered).take(limit)
                }
            }

        renderRuns(ctx, profile, runs, warnings.messages)
    }

    private fun validateFlags() {
        requireUsage(!(mineFlag && allFlag)) { "Cannot combine --mine and --all" }
        requireUsage(limit in 1..MAX_LIST_LIMIT) { "--limit must be between 1 and $MAX_LIST_LIMIT, got $limit" }
    }

    private suspend fun fetchRuns(
        warnings: WarningLog,
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        resolvedJob: ResolvedJobTarget?,
        branch: String?,
    ): List<RunSummary> =
        when {
            allFlag -> fetchAllBranchRuns(client, profile, resolvedJob)
            mineFlag || resolvedJob == null -> fetchMineRuns(warnings, client, profile, resolvedJob, branch)
            else -> fetchDefaultTargetRuns(warnings, client, profile, resolvedJob, branch)
        }

    private suspend fun fetchAllBranchRuns(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        resolvedJob: ResolvedJobTarget?,
    ): List<RunSummary> {
        val target =
            requireNotNullUsage(resolvedJob) {
                "--all requires a target job (pass -j/--job or run inside a mapped git repository)"
            }
        return RunDiscovery.collectRunsForJob(
            client = client,
            profile = profile,
            query =
                JobRunQuery(
                    jenkinsJobPath = target.jenkinsPath,
                    jobDisplayName = target.displayName,
                    branch = null,
                    limit = limit,
                    allowNotFound = false,
                ),
        )
    }

    private suspend fun fetchMineRuns(
        warnings: WarningLog,
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        resolvedJob: ResolvedJobTarget?,
        branch: String?,
    ): List<RunSummary> {
        val snapshot =
            RunDiscovery.collectAllConfiguredSnapshot(
                client = client,
                profile = profile,
                buildsPerJob = limit,
                onWarning = warnings::warn,
            )
        return RunDiscovery.filterMine(
            allRuns = snapshot.runs,
            profile = profile,
            targetJobDisplayName = resolvedJob?.displayName,
            targetBranch = branch,
            changeRequestChildrenByJobAndBranch = snapshot.changeRequestChildrenByJobAndBranch,
        )
    }

    private suspend fun fetchDefaultTargetRuns(
        warnings: WarningLog,
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        resolvedJob: ResolvedJobTarget,
        branch: String?,
    ): List<RunSummary> {
        val targetRuns =
            RunDiscovery.collectRunsForJob(
                client = client,
                profile = profile,
                query =
                    JobRunQuery(
                        jenkinsJobPath = resolvedJob.jenkinsPath,
                        jobDisplayName = resolvedJob.displayName,
                        branch = branch,
                        limit = limit,
                        allowNotFound = jobFlag == null && branchFlag == null,
                    ),
            )
        if (targetRuns.isEmpty()) return emptyList()

        // COMMANDS-01: only exclude resolvedJob when branch is null (whole job tree already fetched);
        // when scoped to a branch, sibling branches of the same multibranch job may still be downstream targets.
        val excludedPaths = if (branch == null) setOf(resolvedJob.jenkinsPath) else emptySet()
        val allConfigured =
            RunDiscovery.collectAllConfiguredRuns(
                client = client,
                profile = profile,
                buildsPerJob = limit,
                includeQueue = false,
                excludeJobPaths = excludedPaths,
                onWarning = warnings::warn,
                // COMMANDS-07: this scan only decorates the target job's runs with downstream refs.
                jobErrorPolicy = JobErrorPolicy.WARN_AND_SKIP,
            )
        val deduped = LinkedHashMap<String, RunSummary>()
        targetRuns.forEach { deduped[it.runId] = it }
        allConfigured.forEach { deduped.putIfAbsent(it.runId, it) }

        val targetIds = targetRuns.mapTo(HashSet(), RunSummary::runId)
        return RunDiscovery.attachDownstreamRefs(deduped.values.toList(), profile)
            .filter { it.runId in targetIds }
    }

    private fun renderRuns(
        ctx: CliContext,
        profile: ResolvedProfileConfig,
        runs: List<RunSummary>,
        warnings: List<String>,
    ) {
        when {
            ctx.global.json -> {
                val payload = RunListJson(profile = profile.name, runs = runs, warnings = warnings)
                echoMachine(JsonCodec.encode(RunListJson.serializer(), payload))
            }

            ctx.global.quiet -> runs.forEach { echoMachine(it.runId) }

            runs.isEmpty() -> renderEmptyHint(profile)

            else -> renderHumanTable(ctx, runs)
        }
    }

    private fun renderEmptyHint(profile: ResolvedProfileConfig) {
        // COMMANDS-02: bare `run list` on a profile with no configured `jobs:` prints an actionable hint.
        if (profile.jobs.isEmpty() && jobFlag == null) {
            echo(
                "No runs found. Profile '${profile.name}' has no configured jobs — " +
                    "try '-j <jenkins-path> --all', run 'jnks job list', or configure 'jobs:' in profiles/${profile.name}.yaml.",
            )
        } else {
            echo("No runs found.")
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

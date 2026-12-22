package io.jnkscli.cli

import io.jnkscli.core.config.ResolvedJobConfig
import io.jnkscli.core.config.ResolvedProfileConfig
import io.jnkscli.core.model.ConfiguredJobLookup
import io.jnkscli.core.model.ConfiguredJobRef
import io.jnkscli.core.model.ForbiddenException
import io.jnkscli.core.model.JnksException
import io.jnkscli.core.model.NotFoundException
import io.jnkscli.core.model.QueueTaskMatcher
import io.jnkscli.core.model.RunSummary
import io.jnkscli.core.model.RuntimeJnksException
import io.jnkscli.core.model.Spec
import io.jnkscli.jenkins.JenkinsClient
import io.jnkscli.jenkins.JobTreeItem
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal data class ConfiguredRunsSnapshot(
    val runs: List<RunSummary>,
    val changeRequestChildrenByJobAndBranch: Map<JobBranchKey, Set<String>> = emptyMap(),
)

private data class ConfiguredTreeFetch(
    val job: ResolvedJobConfig,
    val tree: JobTreeItem?,
    val warnings: List<String>,
    val error: JnksException? = null,
)

/**
 * How a scan over configured jobs treats a job that cannot be read (`COMMANDS-07`).
 *
 * [WARN_AND_SKIP] is only for secondary downstream lookups, where one unreadable job must never replace
 * the result of the run the user asked about. [WARN_UNLESS_ALL_FAIL] is for the `status` dashboard, which shows
 * the jobs it can read and fails only when there are none. Scans that pick runs to act on (`--mine`) propagate.
 */
internal enum class JobErrorPolicy {
    PROPAGATE,
    WARN_AND_SKIP,
    WARN_UNLESS_ALL_FAIL,
}

/** Errors confined to one job. HTTP 401 is excluded: rejected credentials affect every request. */
internal fun JnksException.isIsolatedJobError(): Boolean =
    this is ForbiddenException || this is NotFoundException || this is RuntimeJnksException

internal data class JobRunQuery(
    val jenkinsJobPath: String,
    val jobDisplayName: String,
    val branch: String?,
    val limit: Int,
    val includeQueue: Boolean = true,
    val allowNotFound: Boolean = false,
)

/**
 * Fetches builds and active queue entries from Jenkins using batched `tree=` queries
 * (`API-03`, `COMMANDS-02`, `COMMANDS-07`).
 */
@Spec("API-03", "COMMANDS-02", "COMMANDS-07")
internal object RunCollector {
    private const val MAX_CONCURRENT_JOB_FETCHES: Int = 4

    suspend fun collectAllConfiguredSnapshot(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        buildsPerJob: Int = 10,
        includeQueue: Boolean = true,
        excludeJobPaths: Set<String> = emptySet(),
        onWarning: ((String) -> Unit)? = null,
        jobErrorPolicy: JobErrorPolicy = JobErrorPolicy.PROPAGATE,
    ): ConfiguredRunsSnapshot {
        val byId = LinkedHashMap<String, RunSummary>()
        val crIndex = LinkedHashMap<JobBranchKey, MutableSet<String>>()
        val branchProjects = HashSet<String>()
        val excludedNormalized = excludeJobPaths.mapTo(HashSet()) { it.trim('/') }
        val jobs = profile.jobs.values.filterNot { it.path.trim('/') in excludedNormalized }
        val fetched = fetchConfiguredTrees(client, profile, jobs, buildsPerJob, jobErrorPolicy)
        if (jobErrorPolicy == JobErrorPolicy.WARN_UNLESS_ALL_FAIL) requireOneReadableJob(fetched)
        for ((job, tree, warnings) in fetched) {
            warnings.forEach { onWarning?.invoke(it) }
            if (tree == null) continue
            tree.builds.forEach { byId.putIfAbsent(it.runId, it) }
            tree.children.forEach { child -> child.builds.forEach { byId.putIfAbsent(it.runId, it) } }
            indexChangeRequests(tree, job.alias, crIndex)
            if (tree.isBranchProject()) branchProjects += job.alias
        }
        if (includeQueue) {
            collectActiveQueueRuns(client, profile.name, profile)
                .filterNot { it.child == null && it.job in branchProjects }
                .forEach { byId.putIfAbsent(it.runId, it) }
        }
        return ConfiguredRunsSnapshot(
            runs = DownstreamAndMineResolver.attachDownstreamRefs(byId.values.toList(), profile),
            changeRequestChildrenByJobAndBranch = crIndex,
        )
    }

    /** Reports a retryable error over a permanent one, so `status --watch` keeps refreshing while Jenkins restarts. */
    private fun requireOneReadableJob(fetched: List<ConfiguredTreeFetch>) {
        if (fetched.any { it.tree != null }) return
        val errors = fetched.mapNotNull(ConfiguredTreeFetch::error)
        throw errors.firstOrNull { it is RuntimeJnksException } ?: errors.firstOrNull() ?: return
    }

    private suspend fun fetchConfiguredTrees(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        jobs: List<ResolvedJobConfig>,
        buildsPerJob: Int,
        jobErrorPolicy: JobErrorPolicy,
    ): List<ConfiguredTreeFetch> {
        if (jobs.isEmpty()) return emptyList()
        val semaphore = Semaphore(MAX_CONCURRENT_JOB_FETCHES)
        return coroutineScope {
            jobs.map { job ->
                async {
                    semaphore.withPermit { fetchConfiguredTree(client, profile, job, buildsPerJob, jobErrorPolicy) }
                }
            }.awaitAll()
        }
    }

    private suspend fun fetchConfiguredTree(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        job: ResolvedJobConfig,
        buildsPerJob: Int,
        jobErrorPolicy: JobErrorPolicy,
    ): ConfiguredTreeFetch {
        val warnings = mutableListOf<String>()
        var error: JnksException? = null
        val tree =
            try {
                fetchTreeOrNull(
                    client = client,
                    jenkinsPath = job.path,
                    buildsPerJob = buildsPerJob,
                    profile = profile,
                    jobAliasResolver = profile::aliasForJobPath,
                    allowNotFound = true,
                    onNotFoundWarning = {
                        warnings +=
                            "Warning: configured job '${job.alias}' (${job.path}) returned HTTP 404; " +
                            "verify 'path' in profile '${profile.name}'."
                    },
                )
            } catch (e: JnksException) {
                if (jobErrorPolicy == JobErrorPolicy.PROPAGATE || !e.isIsolatedJobError()) throw e
                error = e
                val purpose = if (jobErrorPolicy == JobErrorPolicy.WARN_AND_SKIP) " while looking for downstream runs" else ""
                warnings +=
                    "Warning: skipped configured job '${job.alias}'$purpose; " +
                    "results may be incomplete: ${TerminalSanitizer.sanitizeCell(e.message)}"
                null
            }
        return ConfiguredTreeFetch(job, tree, warnings, error)
    }

    suspend fun collectRunsForJob(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        query: JobRunQuery,
    ): List<RunSummary> {
        val fetched = fetchJobOrBranchBuildsWithChangeRequests(client, profile, query)
        if (!query.includeQueue) return fetched.runs
        // COMMANDS-03: match only the job asked for, so it need not be configured and an alias for one of its
        // branches cannot claim the entry.
        val queued = collectActiveQueueRuns(client, profile.name, SingleJobLookup(query))
        return fetched.runs + queued.filter { fetched.ownsQueued(it.child) }
    }

    private class JobBuilds(
        val runs: List<RunSummary>,
        val ownsQueued: (child: String?) -> Boolean,
    )

    private class SingleJobLookup(
        private val query: JobRunQuery,
    ) : ConfiguredJobLookup {
        override fun configuredJobRefs() = listOf(ConfiguredJobRef(alias = query.jobDisplayName, path = query.jenkinsJobPath))

        override fun aliasForJobPath(jobPath: String): String = if (jobPath == query.jenkinsJobPath) query.jobDisplayName else jobPath

        override fun fullPathForJobRef(jobRef: String): String = if (jobRef == query.jobDisplayName) query.jenkinsJobPath else jobRef
    }

    /** Whether builds belong to the branches, so a queue entry for the job itself is a scan for branches (`COMMANDS-03`). */
    private fun JobTreeItem.isBranchProject(): Boolean =
        builds.isEmpty() && (children.isNotEmpty() || clazz.orEmpty().endsWith("MultiBranchProject"))

    private fun indexChangeRequests(
        tree: JobTreeItem,
        jobDisplayName: String,
        target: MutableMap<JobBranchKey, MutableSet<String>>,
    ) {
        for (child in tree.children) {
            val cr = child.changeRequest ?: continue
            if (cr.isFork) continue
            val sourceBranch = cr.sourceBranch ?: continue
            target.getOrPut(JobBranchKey(jobDisplayName, sourceBranch)) { LinkedHashSet() }.add(child.decodedName)
        }
    }

    private suspend fun fetchTreeOrNull(
        client: JenkinsClient,
        jenkinsPath: String,
        buildsPerJob: Int,
        profile: ResolvedProfileConfig,
        jobAliasResolver: (String) -> String,
        allowNotFound: Boolean = true,
        onNotFoundWarning: (() -> Unit)? = null,
    ): JobTreeItem? =
        try {
            client.getJobTree(
                jenkinsPath = jenkinsPath,
                buildsPerJob = buildsPerJob,
                profileName = profile.name,
                jobAliasResolver = jobAliasResolver,
            )
        } catch (e: NotFoundException) {
            if (allowNotFound) {
                onNotFoundWarning?.invoke()
                null
            } else {
                throw e
            }
        }

    private suspend fun fetchJobOrBranchBuildsWithChangeRequests(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        query: JobRunQuery,
    ): JobBuilds {
        val aliasResolver: (String) -> String = { path ->
            if (path == query.jenkinsJobPath) query.jobDisplayName else profile.aliasForJobPath(path)
        }
        val branch = query.branch
        if (branch == null) {
            val tree = fetchTreeOrNull(client, query.jenkinsJobPath, query.limit, profile, aliasResolver, query.allowNotFound)
            val all = if (tree != null) tree.builds + tree.children.flatMap(JobTreeItem::builds) else emptyList()
            val scansForBranches = tree?.isBranchProject() == true
            return JobBuilds(all) { child -> child != null || !scansForBranches }
        }

        // COMMANDS-02: inspect multibranch tree so branch listings include both the branch child
        // and any associated GitLab/GitHub MR/PR child whose sourceBranch matches `branch`.
        val tree = fetchTreeOrNull(client, query.jenkinsJobPath, query.limit, profile, aliasResolver, allowNotFound = true)
        extractMatchingBranchBuilds(tree, branch)?.let { return it }

        val fallback = fetchBranchFallbackRuns(client, profile, query, branch)
        return JobBuilds(fallback) { it == branch }
    }

    private suspend fun fetchBranchFallbackRuns(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        query: JobRunQuery,
        branch: String,
    ): List<RunSummary> =
        try {
            client.listJobRuns(
                jenkinsJobPath = query.jenkinsJobPath,
                child = branch,
                limit = query.limit,
                profileName = profile.name,
                jobDisplayName = query.jobDisplayName,
            )
        } catch (e: NotFoundException) {
            if (query.allowNotFound) emptyList() else throw e
        }

    private fun extractMatchingBranchBuilds(
        tree: JobTreeItem?,
        branch: String,
    ): JobBuilds? {
        if (tree == null || tree.children.isEmpty()) return null
        val matchingChildren =
            tree.children.filter { child ->
                val cr = child.changeRequest
                child.decodedName == branch || (cr != null && !cr.isFork && cr.sourceBranch == branch)
            }
        if (matchingChildren.isEmpty()) return null
        val childNames =
            buildSet {
                matchingChildren.forEach { add(it.decodedName) }
                add(branch)
            }
        return JobBuilds(matchingChildren.flatMap(JobTreeItem::builds)) { it in childNames }
    }

    private suspend fun collectActiveQueueRuns(
        client: JenkinsClient,
        profileName: String,
        jobs: ConfiguredJobLookup,
    ): List<RunSummary> {
        // COMMANDS-07: never swallow auth/forbidden/server errors; only degrade if the queue endpoint itself is 404.
        val queueItems =
            try {
                client.getQueueItems()
            } catch (_: NotFoundException) {
                return emptyList()
            }
        return queueItems.mapNotNull { item ->
            if (item.cancelled || item.executableNumber != null) {
                null
            } else {
                QueueTaskMatcher.queueItemToRunSummary(item, profileName, jobs, client.config.normalizedBaseUrl)
            }
        }
    }
}

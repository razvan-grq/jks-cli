package io.jkscli.cli

import io.jkscli.core.config.ResolvedProfileConfig
import io.jkscli.core.model.QueueItem
import io.jkscli.core.model.QueueTaskMatcher
import io.jkscli.core.model.RunSummary
import io.jkscli.core.model.Spec
import io.jkscli.jenkins.JenkinsClient
import io.jkscli.jenkins.JobChildSummary

/**
 * Shared discovery facade for `run list`, `run view`, `run watch`, `run log --downstream`,
 * `run save`, and `run start`, delegating to [RunCollector], [DownstreamAndMineResolver],
 * and [QueueTaskMatcher].
 */
@Spec("COMMANDS-01", "COMMANDS-02", "COMMANDS-03", "COMMANDS-07", "API-03", "TRIGGER-04")
internal object RunDiscovery {
    suspend fun collectAllConfiguredSnapshot(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        buildsPerJob: Int = 10,
        includeQueue: Boolean = true,
        excludeJobPaths: Set<String> = emptySet(),
        onWarning: ((String) -> Unit)? = null,
    ): ConfiguredRunsSnapshot =
        RunCollector.collectAllConfiguredSnapshot(client, profile, buildsPerJob, includeQueue, excludeJobPaths, onWarning)

    suspend fun collectAllConfiguredRuns(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        buildsPerJob: Int = 10,
        includeQueue: Boolean = true,
        excludeJobPaths: Set<String> = emptySet(),
        onWarning: ((String) -> Unit)? = null,
    ): List<RunSummary> =
        collectAllConfiguredSnapshot(client, profile, buildsPerJob, includeQueue, excludeJobPaths, onWarning).runs

    suspend fun collectRunsForJob(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        query: JobRunQuery,
    ): List<RunSummary> = RunCollector.collectRunsForJob(client, profile, query)

    fun filterMine(
        allRuns: List<RunSummary>,
        profile: ResolvedProfileConfig,
        targetJobDisplayName: String? = null,
        targetBranch: String? = null,
        changeRequestChildrenByJobAndBranch: Map<JobBranchKey, Set<String>> = emptyMap(),
    ): List<RunSummary> =
        DownstreamAndMineResolver.filterMine(
            allRuns = allRuns,
            profile = profile,
            targetJobDisplayName = targetJobDisplayName,
            targetBranch = targetBranch,
            changeRequestChildrenByJobAndBranch = changeRequestChildrenByJobAndBranch,
        )

    fun findChangeRequestForBranch(
        children: List<JobChildSummary>,
        branch: String,
    ): JobChildSummary? = DownstreamAndMineResolver.findChangeRequestForBranch(children, branch)

    fun sortNewestFirst(runs: List<RunSummary>): List<RunSummary> =
        DownstreamAndMineResolver.sortNewestFirst(runs)

    suspend fun discoverDownstream(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        parentJobPath: String,
        parentChild: String?,
        parentNumber: Int,
        buildsPerJob: Int = 10,
    ): List<DiscoveredDownstream> {
        val allRuns =
            collectAllConfiguredRuns(
                client = client,
                profile = profile,
                buildsPerJob = buildsPerJob,
                includeQueue = false,
            )
        return DownstreamAndMineResolver.matchDownstreamCandidates(
            allRuns = allRuns,
            profile = profile,
            parentJobPath = parentJobPath,
            parentChild = parentChild,
            parentNumber = parentNumber,
        )
    }

    fun attachDownstreamRefs(
        runs: List<RunSummary>,
        profile: ResolvedProfileConfig,
    ): List<RunSummary> = DownstreamAndMineResolver.attachDownstreamRefs(runs, profile)

    fun verifyQueueItemMatchesJob(
        item: QueueItem,
        jenkinsJobPath: String,
        child: String?,
        baseUrl: String,
    ) = QueueTaskMatcher.verifyQueueItemMatchesJob(item, jenkinsJobPath, child, baseUrl)

    fun queueItemToRunSummary(
        item: QueueItem,
        profile: ResolvedProfileConfig,
        baseUrl: String = profile.url,
    ): RunSummary? = QueueTaskMatcher.queueItemToRunSummary(item, profile.name, profile, baseUrl)
}

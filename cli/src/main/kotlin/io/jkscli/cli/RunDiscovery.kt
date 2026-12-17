package io.jkscli.cli

import io.jkscli.core.config.ResolvedProfileConfig
import io.jkscli.core.model.CauseKind
import io.jkscli.core.model.DownstreamRunRef
import io.jkscli.core.model.JenkinsPathEncoder
import io.jkscli.core.model.NotFoundException
import io.jkscli.core.model.QueueItem
import io.jkscli.core.model.RunId
import io.jkscli.core.model.RunRef
import io.jkscli.core.model.RunStatus
import io.jkscli.core.model.RunSummary
import io.jkscli.jenkins.ArchiveTarget
import io.jkscli.jenkins.JenkinsClient
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

internal data class DiscoveredDownstream(
    val ref: DownstreamRunRef,
    val archiveTarget: ArchiveTarget,
)

/**
 * Shared discovery engine for `run list`, `run view`, `run watch`, `run log --downstream`, and `run save`:
 * - Collects builds + queued items across configured jobs using batched `tree=` calls (S6).
 * - Implements SPEC Section 3's `--mine` union (`UserIdCause` ∪ target branch ∪ upstream-linked downstream).
 * - Links downstream runs across standalone and multibranch upstream projects.
 */
internal object RunDiscovery {
    suspend fun collectAllConfiguredRuns(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        buildsPerJob: Int = 10,
        includeQueue: Boolean = true,
    ): List<RunSummary> {
        val byId = LinkedHashMap<String, RunSummary>()
        for (job in profile.jobs.values) {
            fetchTreeBuildsOrEmpty(client, job.path, buildsPerJob, profile, profile::aliasForJobPath)
                .forEach { byId.putIfAbsent(it.runId, it) }
        }
        if (includeQueue) {
            collectActiveQueueRuns(client, profile).forEach { byId.putIfAbsent(it.runId, it) }
        }
        return attachDownstreamRefs(byId.values.toList(), profile)
    }

    suspend fun collectRunsForJob(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        jenkinsJobPath: String,
        jobDisplayName: String,
        branch: String?,
        limit: Int,
        includeQueue: Boolean = true,
    ): List<RunSummary> {
        val runs =
            fetchJobOrBranchBuilds(
                client = client,
                profile = profile,
                jenkinsJobPath = jenkinsJobPath,
                jobDisplayName = jobDisplayName,
                branch = branch,
                limit = limit,
            ).toMutableList()

        if (includeQueue) {
            collectActiveQueueRuns(client, profile)
                .filter { q ->
                    (q.job == jobDisplayName || q.job == jenkinsJobPath) &&
                        (branch == null || q.child == branch)
                }
                .forEach { runs.add(it) }
        }

        return runs
    }

    fun filterMine(
        allRuns: List<RunSummary>,
        profile: ResolvedProfileConfig,
        targetJobDisplayName: String? = null,
        targetBranch: String? = null,
    ): List<RunSummary> {
        val selectedIds =
            allRuns
                .filter { isDirectMineRun(it, profile, targetJobDisplayName, targetBranch) }
                .mapTo(LinkedHashSet()) { it.runId }

        expandDownstreamClosure(allRuns, selectedIds, profile)
        return allRuns.filter { it.runId in selectedIds }
    }

    private suspend fun fetchTreeBuildsOrEmpty(
        client: JenkinsClient,
        jenkinsPath: String,
        buildsPerJob: Int,
        profile: ResolvedProfileConfig,
        jobAliasResolver: (String) -> String,
    ): List<RunSummary> {
        val tree =
            try {
                client.getJobTree(
                    jenkinsPath = jenkinsPath,
                    buildsPerJob = buildsPerJob,
                    profileName = profile.name,
                    jobAliasResolver = jobAliasResolver,
                )
            } catch (_: NotFoundException) {
                return emptyList()
            }
        return tree.builds + tree.children.flatMap { it.builds }
    }

    private suspend fun fetchJobOrBranchBuilds(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        jenkinsJobPath: String,
        jobDisplayName: String,
        branch: String?,
        limit: Int,
    ): List<RunSummary> {
        if (branch == null) {
            return fetchTreeBuildsOrEmpty(
                client = client,
                jenkinsPath = jenkinsJobPath,
                buildsPerJob = limit,
                profile = profile,
                jobAliasResolver = { path -> if (path == jenkinsJobPath) jobDisplayName else profile.aliasForJobPath(path) },
            )
        }
        return try {
            client.listJobRuns(
                jenkinsJobPath = jenkinsJobPath,
                child = branch,
                limit = limit,
                profileName = profile.name,
                jobDisplayName = jobDisplayName,
            )
        } catch (_: NotFoundException) {
            emptyList()
        }
    }

    private suspend fun collectActiveQueueRuns(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
    ): List<RunSummary> {
        val queueItems =
            try {
                client.getQueueItems()
            } catch (_: Exception) {
                return emptyList()
            }
        return queueItems
            .filter { !it.cancelled && it.executableNumber == null }
            .mapNotNull { queueItemToRunSummary(it, profile) }
    }

    private fun isDirectMineRun(
        run: RunSummary,
        profile: ResolvedProfileConfig,
        targetJobDisplayName: String?,
        targetBranch: String?,
    ): Boolean {
        val startedByMe =
            run.causes.any { it.kind == CauseKind.USER && it.userId.equals(profile.user, ignoreCase = true) }
        val onTargetBranch =
            targetJobDisplayName != null &&
                targetBranch != null &&
                run.job == targetJobDisplayName &&
                run.child == targetBranch
        return startedByMe || onTargetBranch
    }

    private fun expandDownstreamClosure(
        allRuns: List<RunSummary>,
        selectedIds: MutableSet<String>,
        profile: ResolvedProfileConfig,
    ) {
        var addedAny = true
        while (addedAny) {
            val currentSeeds = allRuns.filter { it.runId in selectedIds && it.number != null }
            val newlyTriggered =
                allRuns
                    .filter { it.runId !in selectedIds }
                    .filter { candidate -> currentSeeds.any { seed -> isTriggeredBy(candidate, seed, profile) } }
                    .map { it.runId }
            addedAny = selectedIds.addAll(newlyTriggered)
        }
    }

    fun sortNewestFirst(runs: List<RunSummary>): List<RunSummary> =
        runs.sortedWith(
            compareByDescending<RunSummary> { it.status == RunStatus.QUEUED }
                .thenByDescending { it.timestampMillis ?: Long.MIN_VALUE }
                .thenByDescending { it.number ?: Int.MIN_VALUE }
                .thenByDescending { it.queueId ?: Long.MIN_VALUE },
        )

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

        val expectedProjects = buildUpstreamProjectKeys(parentJobPath, parentChild)
        return allRuns
            .filter { candidate ->
                candidate.number != null &&
                    candidate.causes.any { cause ->
                        cause.kind == CauseKind.UPSTREAM &&
                            cause.upstreamBuild == parentNumber &&
                            cause.upstreamProject != null &&
                            normalizeUpstreamProject(cause.upstreamProject!!) in expectedProjects
                    }
            }
            .map { candidate ->
                val jobCfg = profile.findJobByAliasOrPath(candidate.job)
                val fullJobPath = jobCfg?.path ?: candidate.job
                val ref =
                    DownstreamRunRef(
                        runId = candidate.runId,
                        jobPath = fullJobPath,
                        number = candidate.number!!,
                        status = candidate.status,
                        url = candidate.url,
                    )
                val archiveTarget =
                    ArchiveTarget(
                        jenkinsJobPath = fullJobPath,
                        child = candidate.child,
                        buildNumber = candidate.number!!,
                        profileName = profile.name,
                        jobDisplayName = candidate.job,
                    )
                DiscoveredDownstream(ref = ref, archiveTarget = archiveTarget)
            }
    }

    fun attachDownstreamRefs(
        runs: List<RunSummary>,
        profile: ResolvedProfileConfig,
    ): List<RunSummary> =
        runs.map { parent ->
            if (parent.number == null) {
                parent
            } else {
                val linked =
                    runs
                        .filter { candidate ->
                            candidate.runId != parent.runId &&
                                candidate.number != null &&
                                isTriggeredBy(candidate, parent, profile)
                        }
                        .map { candidate ->
                            val fullPath = profile.findJobByAliasOrPath(candidate.job)?.path ?: candidate.job
                            DownstreamRunRef(
                                runId = candidate.runId,
                                jobPath = fullPath,
                                number = candidate.number!!,
                                status = candidate.status,
                                url = candidate.url,
                            )
                        }
                if (linked.isEmpty()) parent else parent.copy(downstream = linked)
            }
        }

    fun queueItemToRunSummary(
        item: QueueItem,
        profile: ResolvedProfileConfig,
    ): RunSummary? {
        val taskUrl = item.jobUrl ?: return null
        val matched = matchConfiguredJobFromUrl(taskUrl, profile) ?: return null
        val (jobAlias, child) = matched
        val runId =
            RunId(
                profile = null,
                job = jobAlias,
                child = child,
                ref = RunRef.QueueId(item.id),
            ).canonical()
        return RunSummary(
            profile = profile.name,
            runId = runId,
            job = jobAlias,
            child = child,
            number = null,
            queueId = item.id,
            status = RunStatus.QUEUED,
            url = taskUrl,
            timestampMillis = item.inQueueSinceMillis,
            durationMillis = null,
            estimatedDurationMillis = null,
            causes = item.causes,
        )
    }

    private fun matchConfiguredJobFromUrl(
        taskUrl: String,
        profile: ResolvedProfileConfig,
    ): Pair<String, String?>? {
        val cleanUrl = taskUrl.trimEnd('/')
        for (job in profile.jobs.values) {
            val encodedJobSegment = "/${JenkinsPathEncoder.jobPath(job.path)}"
            val idx = cleanUrl.indexOf(encodedJobSegment)
            if (idx == -1) continue
            val remainder = cleanUrl.substring(idx + encodedJobSegment.length)
            if (remainder.isEmpty()) {
                return job.alias to null
            }
            if (remainder.startsWith("/job/")) {
                val rawChild = remainder.removePrefix("/job/").substringBefore('/')
                val decodedOnce = safeDecode(rawChild)
                val decodedTwice = safeDecode(decodedOnce)
                return job.alias to decodedTwice
            }
        }
        return null
    }

    private fun isTriggeredBy(
        candidate: RunSummary,
        parent: RunSummary,
        profile: ResolvedProfileConfig,
    ): Boolean {
        val parentNum = parent.number ?: return false
        val parentFullPath = profile.findJobByAliasOrPath(parent.job)?.path ?: parent.job
        val expectedKeys = buildUpstreamProjectKeys(parentFullPath, parent.child)
        return candidate.causes.any { cause ->
            cause.kind == CauseKind.UPSTREAM &&
                cause.upstreamBuild == parentNum &&
                cause.upstreamProject != null &&
                normalizeUpstreamProject(cause.upstreamProject!!) in expectedKeys
        }
    }

    private fun buildUpstreamProjectKeys(
        jobPath: String,
        child: String?,
    ): Set<String> {
        val cleanJob = jobPath.trim('/')
        return if (child == null) {
            setOf(cleanJob)
        } else {
            setOf(
                "$cleanJob/$child",
                "$cleanJob/${JenkinsPathEncoder.encodePathSegment(child)}",
            )
        }
    }

    private fun normalizeUpstreamProject(raw: String): String =
        safeDecode(raw.trim('/'))

    private fun safeDecode(raw: String): String =
        try {
            URLDecoder.decode(raw, StandardCharsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            raw
        }
}

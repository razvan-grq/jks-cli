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
import io.jkscli.core.model.Spec
import io.jkscli.core.model.UsageException
import io.jkscli.core.text.PercentCodec
import io.jkscli.jenkins.ArchiveTarget
import io.jkscli.jenkins.JenkinsClient
import io.jkscli.jenkins.JobChildSummary
import io.jkscli.jenkins.JobTreeItem
import java.net.URI

internal data class DiscoveredDownstream(
    val ref: DownstreamRunRef,
    val archiveTarget: ArchiveTarget,
)

internal data class ConfiguredRunsSnapshot(
    val runs: List<RunSummary>,
    val changeRequestChildrenByJobAndBranch: Map<Pair<String, String>, Set<String>> = emptyMap(),
)

/**
 * Shared discovery engine for `run list`, `run view`, `run watch`, `run log --downstream`, `run save`, and `run start`:
 * - Collects builds + queued items across configured jobs using batched `tree=` calls (`API-03`).
 * - Implements the `--mine` union (`COMMANDS-01`, `COMMANDS-02`: `UserIdCause` ∪ target branch ∪ associated MR/PR ∪ downstream).
 * - Links downstream runs across standalone and multibranch upstream projects.
 */
@Spec("COMMANDS-01", "COMMANDS-02", "COMMANDS-03", "COMMANDS-07", "API-03", "TRIGGER-04")
internal object RunDiscovery {
    suspend fun collectAllConfiguredSnapshot(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        buildsPerJob: Int = 10,
        includeQueue: Boolean = true,
        onWarning: ((String) -> Unit)? = null,
    ): ConfiguredRunsSnapshot {
        val byId = LinkedHashMap<String, RunSummary>()
        val crIndex = LinkedHashMap<Pair<String, String>, MutableSet<String>>()
        for (job in profile.jobs.values) {
            val tree =
                fetchTreeOrNull(
                    client = client,
                    jenkinsPath = job.path,
                    buildsPerJob = buildsPerJob,
                    profile = profile,
                    jobAliasResolver = profile::aliasForJobPath,
                    allowNotFound = true,
                    onNotFoundWarning = {
                        onWarning?.invoke(
                            "Warning: configured job '${job.alias}' (${job.path}) returned HTTP 404; " +
                                "verify 'path' in profile '${profile.name}'.",
                        )
                    },
                ) ?: continue
            (tree.builds + tree.children.flatMap { it.builds }).forEach { byId.putIfAbsent(it.runId, it) }
            indexChangeRequests(tree, job.alias, crIndex)
        }
        if (includeQueue) {
            collectActiveQueueRuns(client, profile).forEach { byId.putIfAbsent(it.runId, it) }
        }
        return ConfiguredRunsSnapshot(
            runs = attachDownstreamRefs(byId.values.toList(), profile),
            changeRequestChildrenByJobAndBranch = crIndex,
        )
    }

    suspend fun collectAllConfiguredRuns(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        buildsPerJob: Int = 10,
        includeQueue: Boolean = true,
        onWarning: ((String) -> Unit)? = null,
    ): List<RunSummary> =
        collectAllConfiguredSnapshot(client, profile, buildsPerJob, includeQueue, onWarning).runs

    suspend fun collectRunsForJob(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        jenkinsJobPath: String,
        jobDisplayName: String,
        branch: String?,
        limit: Int,
        includeQueue: Boolean = true,
        allowNotFound: Boolean = false,
    ): List<RunSummary> {
        val (fetchedRuns, matchedChildren) =
            fetchJobOrBranchBuildsWithChangeRequests(
                client = client,
                profile = profile,
                jenkinsJobPath = jenkinsJobPath,
                jobDisplayName = jobDisplayName,
                branch = branch,
                limit = limit,
                allowNotFound = allowNotFound,
            )
        val runs = fetchedRuns.toMutableList()

        if (includeQueue) {
            collectActiveQueueRuns(client, profile)
                .filter { q ->
                    (q.job == jobDisplayName || q.job == jenkinsJobPath) &&
                        (branch == null || q.child in matchedChildren)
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
        changeRequestChildrenByJobAndBranch: Map<Pair<String, String>, Set<String>> = emptyMap(),
    ): List<RunSummary> {
        val associatedCrChildren =
            if (targetJobDisplayName != null && targetBranch != null) {
                changeRequestChildrenByJobAndBranch[targetJobDisplayName to targetBranch].orEmpty()
            } else {
                emptySet()
            }
        val selectedIds =
            allRuns
                .filter { isDirectMineRun(it, profile, targetJobDisplayName, targetBranch, associatedCrChildren) }
                .mapTo(LinkedHashSet()) { it.runId }

        expandDownstreamClosure(allRuns, selectedIds, profile)
        return allRuns.filter { it.runId in selectedIds }
    }

    fun findChangeRequestForBranch(
        children: List<JobChildSummary>,
        branch: String,
    ): JobChildSummary? =
        children.firstOrNull { child ->
            val cr = child.changeRequest
            cr != null && !cr.isFork && cr.sourceBranch == branch
        }

    private fun indexChangeRequests(
        tree: JobTreeItem,
        jobDisplayName: String,
        target: MutableMap<Pair<String, String>, MutableSet<String>>,
    ) {
        for (child in tree.children) {
            val sourceBranch = child.changeRequest?.sourceBranch ?: continue
            target.getOrPut(jobDisplayName to sourceBranch) { LinkedHashSet() }.add(child.decodedName)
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
        jenkinsJobPath: String,
        jobDisplayName: String,
        branch: String?,
        limit: Int,
        allowNotFound: Boolean,
    ): Pair<List<RunSummary>, Set<String>> {
        val aliasResolver: (String) -> String = { path ->
            if (path == jenkinsJobPath) jobDisplayName else profile.aliasForJobPath(path)
        }
        if (branch == null) {
            val tree =
                fetchTreeOrNull(
                    client = client,
                    jenkinsPath = jenkinsJobPath,
                    buildsPerJob = limit,
                    profile = profile,
                    jobAliasResolver = aliasResolver,
                    allowNotFound = allowNotFound,
                )
            val all = if (tree != null) tree.builds + tree.children.flatMap { it.builds } else emptyList()
            return all to emptySet()
        }

        // COMMANDS-02: inspect multibranch tree so branch listings include both the branch child
        // and any associated GitLab/GitHub MR/PR child whose sourceBranch matches `branch`.
        val tree =
            fetchTreeOrNull(
                client = client,
                jenkinsPath = jenkinsJobPath,
                buildsPerJob = limit,
                profile = profile,
                jobAliasResolver = aliasResolver,
                allowNotFound = true,
            )
        if (tree != null && tree.children.isNotEmpty()) {
            val matchingChildren =
                tree.children.filter { child ->
                    child.decodedName == branch || child.changeRequest?.sourceBranch == branch
                }
            if (matchingChildren.isNotEmpty()) {
                val childNames = matchingChildren.mapTo(LinkedHashSet()) { it.decodedName }
                childNames.add(branch)
                return matchingChildren.flatMap { it.builds } to childNames
            }
        }

        val fallback =
            try {
                client.listJobRuns(
                    jenkinsJobPath = jenkinsJobPath,
                    child = branch,
                    limit = limit,
                    profileName = profile.name,
                    jobDisplayName = jobDisplayName,
                )
            } catch (e: NotFoundException) {
                if (allowNotFound) emptyList() else throw e
            }
        return fallback to setOf(branch)
    }

    private suspend fun collectActiveQueueRuns(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
    ): List<RunSummary> {
        // COMMANDS-07: never swallow auth/forbidden/server errors; only degrade if the queue endpoint itself is 404.
        val queueItems =
            try {
                client.getQueueItems()
            } catch (_: NotFoundException) {
                return emptyList()
            }
        return queueItems
            .filter { !it.cancelled && it.executableNumber == null }
            .mapNotNull { queueItemToRunSummary(it, profile, client.config.normalizedBaseUrl) }
    }

    private fun isDirectMineRun(
        run: RunSummary,
        profile: ResolvedProfileConfig,
        targetJobDisplayName: String?,
        targetBranch: String?,
        associatedCrChildren: Set<String> = emptySet(),
    ): Boolean {
        val startedByMe =
            run.causes.any { it.kind == CauseKind.USER && it.userId.equals(profile.user, ignoreCase = true) }
        val onTargetBranch =
            targetJobDisplayName != null &&
                targetBranch != null &&
                run.job == targetJobDisplayName &&
                (run.child == targetBranch || run.child in associatedCrChildren)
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

    /**
     * Verifies that a queue item's `task.url` matches the `<job>[:<child>]` named by the user
     * in `<job>[:<child>]#q<id>` (`COMMANDS-03`).
     */
    fun verifyQueueItemMatchesJob(
        item: QueueItem,
        jenkinsJobPath: String,
        child: String?,
        baseUrl: String,
    ) {
        val taskUrl = item.jobUrl ?: return
        val relPath = extractRelativePath(taskUrl, baseUrl)
        val expectedPrefix = "/${JenkinsPathEncoder.jobPath(jenkinsJobPath)}"
        val matches =
            when {
                relPath == null -> false
                child == null -> relPath == expectedPrefix
                relPath.startsWith("$expectedPrefix/job/") -> {
                    val rawChild = relPath.removePrefix("$expectedPrefix/job/")
                    '/' !in rawChild && decodeBranchSegment(rawChild) == child
                }
                else -> false
            }
        if (!matches) {
            val expectedLabel = if (child != null) "$jenkinsJobPath:$child" else jenkinsJobPath
            throw UsageException(
                "Queue item #q${item.id} belongs to '$taskUrl', not requested job '$expectedLabel'",
            )
        }
    }

    fun queueItemToRunSummary(
        item: QueueItem,
        profile: ResolvedProfileConfig,
        baseUrl: String = profile.url,
    ): RunSummary? {
        val taskUrl = item.jobUrl ?: return null
        val matched = matchConfiguredJobFromUrl(taskUrl, profile, baseUrl) ?: return null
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

    /**
     * Matches a queue item's `task.url` against configured jobs strictly from the root path after [baseUrl]
     * (`COMMANDS-03`: prevents `/job/Service` from accidentally matching `/job/Folder/job/Service`).
     */
    private fun matchConfiguredJobFromUrl(
        taskUrl: String,
        profile: ResolvedProfileConfig,
        baseUrl: String,
    ): Pair<String, String?>? {
        val relPath = extractRelativePath(taskUrl, baseUrl) ?: return null
        for (job in profile.jobs.values) {
            if (relPath == "/${JenkinsPathEncoder.jobPath(job.path)}") {
                return job.alias to null
            }
        }
        for (job in profile.jobs.values) {
            val prefix = "/${JenkinsPathEncoder.jobPath(job.path)}/job/"
            if (!relPath.startsWith(prefix)) continue
            val rawChild = relPath.removePrefix(prefix)
            if ('/' !in rawChild && rawChild.isNotEmpty()) {
                return job.alias to decodeBranchSegment(rawChild)
            }
        }
        return null
    }

    private fun extractRelativePath(
        taskUrl: String,
        baseUrl: String,
    ): String? {
        val basePath = runCatching { URI(baseUrl.trimEnd('/')).rawPath.orEmpty().trimEnd('/') }.getOrDefault("")
        val rawTaskPath =
            if (taskUrl.contains("://")) {
                runCatching { URI(taskUrl).rawPath }.getOrNull() ?: return null
            } else {
                "/" + taskUrl.trimStart('/')
            }.trimEnd('/')

        // COMMANDS-03: strip matching baseUrl path prefix when present; otherwise anchor at the
        // first `/job/` segment so internal proxy prefixes (`/ci/job/...`) still match exact job
        // roots without matching nested folders (`/job/Folder/job/Service` != `/job/Service`).
        return when {
            basePath.isNotEmpty() && rawTaskPath.startsWith("$basePath/") ->
                rawTaskPath.removePrefix(basePath)
            rawTaskPath.startsWith("/job/") -> rawTaskPath
            else -> {
                val jobIdx = rawTaskPath.indexOf("/job/")
                if (jobIdx >= 0) rawTaskPath.substring(jobIdx) else null
            }
        }
    }

    private fun decodeBranchSegment(rawChild: String): String {
        val once = PercentCodec.decodePreservingPlus(rawChild)
        return PercentCodec.decodePreservingPlus(once)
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
                "$cleanJob/${JenkinsPathEncoder.encodeBranchJobName(child)}",
                "$cleanJob/${JenkinsPathEncoder.encodePathSegment(child)}",
            )
        }
    }

    private fun normalizeUpstreamProject(raw: String): String =
        PercentCodec.decodePreservingPlus(raw.trim('/'))
}

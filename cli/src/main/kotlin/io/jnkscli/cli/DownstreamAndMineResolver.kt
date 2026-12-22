package io.jnkscli.cli

import io.jnkscli.core.config.ResolvedProfileConfig
import io.jnkscli.core.model.CauseKind
import io.jnkscli.core.model.DownstreamMatcher
import io.jnkscli.core.model.DownstreamMatcher.triggeredBy
import io.jnkscli.core.model.DownstreamRunRef
import io.jnkscli.core.model.JenkinsJobPath
import io.jnkscli.core.model.RunSummary
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.UpstreamBuildKey
import io.jnkscli.jenkins.ArchiveTarget
import io.jnkscli.jenkins.JobChildSummary

internal data class JobBranchKey(
    val jobDisplayName: String,
    val branch: String,
)

internal data class DiscoveredDownstream(
    val ref: DownstreamRunRef,
    val archiveTarget: ArchiveTarget,
)

/**
 * CLI-layer adapter over [DownstreamMatcher] for `--mine` filtering, MR/PR branch association,
 * and downstream archive target discovery (`COMMANDS-01`, `COMMANDS-02`, `TRIGGER-04`).
 */
@Spec("COMMANDS-01", "COMMANDS-02", "TRIGGER-04")
internal object DownstreamAndMineResolver {
    fun filterMine(
        allRuns: List<RunSummary>,
        profile: ResolvedProfileConfig,
        targetJobDisplayName: String? = null,
        targetBranch: String? = null,
        changeRequestChildrenByJobAndBranch: Map<JobBranchKey, Set<String>> = emptyMap(),
    ): List<RunSummary> {
        val associatedCrChildren =
            if (targetJobDisplayName != null && targetBranch != null) {
                changeRequestChildrenByJobAndBranch[JobBranchKey(targetJobDisplayName, targetBranch)].orEmpty()
            } else {
                emptySet()
            }
        val selectedIds =
            allRuns
                .asSequence()
                .filter { isDirectMineRun(it, profile, targetJobDisplayName, targetBranch, associatedCrChildren) }
                .mapTo(LinkedHashSet(), RunSummary::runId)

        expandDownstreamClosure(allRuns, selectedIds, profile)
        return allRuns.filter { it.runId in selectedIds }
    }

    fun findChangeRequestForBranch(
        children: List<JobChildSummary>,
        branch: String,
    ): JobChildSummary? =
        children.firstOrNull { child ->
            val cr = child.changeRequest
            cr != null && !cr.isFork && cr.sourceBranch.equals(branch, ignoreCase = true)
        }

    fun sortNewestFirst(runs: List<RunSummary>): List<RunSummary> =
        DownstreamMatcher.sortNewestFirst(runs)

    fun matchDownstreamCandidates(
        allRuns: List<RunSummary>,
        profile: ResolvedProfileConfig,
        parentJobPath: String,
        parentChild: String?,
        parentNumber: Int,
    ): List<DiscoveredDownstream> {
        val parentKey = DownstreamMatcher.upstreamKey(JenkinsJobPath.of(parentJobPath), parentChild, parentNumber)
        return allRuns.mapNotNull { candidate ->
            val buildNumber = candidate.number ?: return@mapNotNull null
            if (!(candidate triggeredBy parentKey)) {
                return@mapNotNull null
            }
            val fullJobPath = profile.fullPathForJobRef(candidate.job)
            val ref =
                DownstreamRunRef(
                    runId = candidate.runId,
                    jobPath = fullJobPath,
                    number = buildNumber,
                    status = candidate.status,
                    url = candidate.url,
                )
            val archiveTarget =
                ArchiveTarget(
                    jenkinsJobPath = fullJobPath,
                    child = candidate.child,
                    buildNumber = buildNumber,
                    profileName = profile.name,
                    jobDisplayName = candidate.job,
                )
            DiscoveredDownstream(ref = ref, archiveTarget = archiveTarget)
        }
    }

    fun attachDownstreamRefs(
        runs: List<RunSummary>,
        profile: ResolvedProfileConfig,
    ): List<RunSummary> {
        val index = indexByUpstreamCause(runs)
        return runs.map { parent ->
            val parentKey = toUpstreamBuildKey(parent, profile) ?: return@map parent
            val linked = lookupDownstreamRefs(index, parent, parentKey, profile)
            if (linked.isEmpty()) parent else parent.copy(downstream = linked)
        }
    }

    private fun indexByUpstreamCause(runs: List<RunSummary>): Map<Pair<String, Int>, List<RunSummary>> {
        val index = HashMap<Pair<String, Int>, MutableList<RunSummary>>()
        for (run in runs) {
            for (cause in run.causes) {
                val project = cause.upstreamProject ?: continue
                val build = cause.upstreamBuild ?: continue
                if (cause.kind != CauseKind.UPSTREAM) continue
                val key = DownstreamMatcher.normalizeUpstreamProject(project) to build
                index.getOrPut(key) { ArrayList(2) }.add(run)
            }
        }
        return index
    }

    private fun lookupDownstreamRuns(
        index: Map<Pair<String, Int>, List<RunSummary>>,
        parentKey: UpstreamBuildKey,
    ): List<RunSummary> {
        val seen = LinkedHashSet<String>()
        return buildList {
            for (project in parentKey.expectedProjects) {
                for (candidate in index[project to parentKey.number].orEmpty()) {
                    if (seen.add(candidate.runId)) {
                        add(candidate)
                    }
                }
            }
        }
    }

    private fun lookupDownstreamRefs(
        index: Map<Pair<String, Int>, List<RunSummary>>,
        parent: RunSummary,
        parentKey: UpstreamBuildKey,
        profile: ResolvedProfileConfig,
    ): List<DownstreamRunRef> =
        lookupDownstreamRuns(index, parentKey).mapNotNull { candidate ->
            val buildNumber = candidate.number ?: return@mapNotNull null
            if (candidate.runId == parent.runId) return@mapNotNull null
            DownstreamRunRef(
                runId = candidate.runId,
                jobPath = profile.fullPathForJobRef(candidate.job),
                number = buildNumber,
                status = candidate.status,
                url = candidate.url,
            )
        }

    private fun isDirectMineRun(
        run: RunSummary,
        profile: ResolvedProfileConfig,
        targetJobDisplayName: String?,
        targetBranch: String?,
        associatedCrChildren: Set<String>,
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
        if (selectedIds.isEmpty()) return
        val index = indexByUpstreamCause(allRuns)
        val queue = ArrayDeque<RunSummary>()
        for (run in allRuns) {
            if (run.runId in selectedIds) {
                queue.addLast(run)
            }
        }
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            val parentKey = toUpstreamBuildKey(current, profile) ?: continue
            for (downstream in lookupDownstreamRuns(index, parentKey)) {
                if (selectedIds.add(downstream.runId)) {
                    queue.addLast(downstream)
                }
            }
        }
    }

    private fun toUpstreamBuildKey(
        parent: RunSummary,
        profile: ResolvedProfileConfig,
    ): UpstreamBuildKey? {
        val parentNum = parent.number ?: return null
        val parentFullPath = JenkinsJobPath.of(profile.fullPathForJobRef(parent.job))
        return DownstreamMatcher.upstreamKey(parentFullPath, parent.child, parentNum)
    }
}

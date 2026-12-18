package io.jkscli.cli

import io.jkscli.core.config.ResolvedProfileConfig
import io.jkscli.core.model.CauseKind
import io.jkscli.core.model.DownstreamMatcher
import io.jkscli.core.model.DownstreamMatcher.triggeredBy
import io.jkscli.core.model.DownstreamRunRef
import io.jkscli.core.model.JenkinsJobPath
import io.jkscli.core.model.RunSummary
import io.jkscli.core.model.Spec
import io.jkscli.core.model.UpstreamBuildKey
import io.jkscli.jenkins.ArchiveTarget
import io.jkscli.jenkins.JobChildSummary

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
            cr != null && !cr.isFork && cr.sourceBranch == branch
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
    ): List<RunSummary> =
        runs.map { parent ->
            if (parent.number == null) {
                parent
            } else {
                val linked = findLinkedDownstreamRefs(runs, parent, profile)
                if (linked.isEmpty()) parent else parent.copy(downstream = linked)
            }
        }

    private fun findLinkedDownstreamRefs(
        runs: List<RunSummary>,
        parent: RunSummary,
        profile: ResolvedProfileConfig,
    ): List<DownstreamRunRef> {
        val parentKey = toUpstreamBuildKey(parent, profile) ?: return emptyList()
        return runs.mapNotNull { candidate ->
            val buildNumber = candidate.number ?: return@mapNotNull null
            if (candidate.runId == parent.runId || !(candidate triggeredBy parentKey)) {
                return@mapNotNull null
            }
            DownstreamRunRef(
                runId = candidate.runId,
                jobPath = profile.fullPathForJobRef(candidate.job),
                number = buildNumber,
                status = candidate.status,
                url = candidate.url,
            )
        }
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
        var addedAny = true
        while (addedAny) {
            val seedKeys =
                allRuns
                    .asSequence()
                    .filter { it.runId in selectedIds }
                    .mapNotNull { toUpstreamBuildKey(it, profile) }
                    .toList()
            val newlyTriggered =
                allRuns
                    .asSequence()
                    .filter { it.runId !in selectedIds }
                    .filter { candidate -> seedKeys.any { seed -> candidate triggeredBy seed } }
                    .map(RunSummary::runId)
                    .toList()
            addedAny = selectedIds.addAll(newlyTriggered)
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

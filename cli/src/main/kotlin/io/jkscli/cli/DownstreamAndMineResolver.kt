package io.jkscli.cli

import io.jkscli.core.config.ResolvedProfileConfig
import io.jkscli.core.model.CauseKind
import io.jkscli.core.model.DownstreamRunRef
import io.jkscli.core.model.JenkinsPathEncoder
import io.jkscli.core.model.RunStatus
import io.jkscli.core.model.RunSummary
import io.jkscli.core.model.Spec
import io.jkscli.core.text.PercentCodec
import io.jkscli.jenkins.ArchiveTarget
import io.jkscli.jenkins.JobChildSummary

internal data class DiscoveredDownstream(
    val ref: DownstreamRunRef,
    val archiveTarget: ArchiveTarget,
)

private data class UpstreamBuildKey(
    val number: Int,
    val expectedProjects: Set<String>,
)

/**
 * Pure domain logic for `--mine` filtering, MR/PR branch association, downstream run linking,
 * and newest-first ordering (`COMMANDS-01`, `COMMANDS-02`, `TRIGGER-04`).
 */
@Spec("COMMANDS-01", "COMMANDS-02", "TRIGGER-04")
internal object DownstreamAndMineResolver {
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

    fun sortNewestFirst(runs: List<RunSummary>): List<RunSummary> =
        runs.sortedWith(
            compareByDescending<RunSummary> { it.status == RunStatus.QUEUED }
                .thenByDescending { it.timestampMillis ?: Long.MIN_VALUE }
                .thenByDescending { it.number ?: Int.MIN_VALUE }
                .thenByDescending { it.queueId ?: Long.MIN_VALUE },
        )

    fun matchDownstreamCandidates(
        allRuns: List<RunSummary>,
        profile: ResolvedProfileConfig,
        parentJobPath: String,
        parentChild: String?,
        parentNumber: Int,
    ): List<DiscoveredDownstream> {
        val parentKey = UpstreamBuildKey(parentNumber, buildUpstreamProjectKeys(parentJobPath, parentChild))
        return allRuns.mapNotNull { candidate ->
            val buildNumber = candidate.number ?: return@mapNotNull null
            if (!(candidate triggeredBy parentKey)) {
                return@mapNotNull null
            }
            val fullJobPath = profile.findJobByAliasOrPath(candidate.job)?.path ?: candidate.job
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
            val fullPath = profile.findJobByAliasOrPath(candidate.job)?.path ?: candidate.job
            DownstreamRunRef(
                runId = candidate.runId,
                jobPath = fullPath,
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
            val seedKeys = allRuns.filter { it.runId in selectedIds }.mapNotNull { toUpstreamBuildKey(it, profile) }
            val newlyTriggered =
                allRuns
                    .filter { it.runId !in selectedIds }
                    .filter { candidate -> seedKeys.any { seed -> candidate triggeredBy seed } }
                    .map { it.runId }
            addedAny = selectedIds.addAll(newlyTriggered)
        }
    }

    private fun toUpstreamBuildKey(
        parent: RunSummary,
        profile: ResolvedProfileConfig,
    ): UpstreamBuildKey? {
        val parentNum = parent.number ?: return null
        val parentFullPath = profile.findJobByAliasOrPath(parent.job)?.path ?: parent.job
        return UpstreamBuildKey(parentNum, buildUpstreamProjectKeys(parentFullPath, parent.child))
    }

    private infix fun RunSummary.triggeredBy(parent: UpstreamBuildKey): Boolean =
        causes.any { cause ->
            val project = cause.upstreamProject
            cause.kind == CauseKind.UPSTREAM &&
                cause.upstreamBuild == parent.number &&
                project != null &&
                normalizeUpstreamProject(project) in parent.expectedProjects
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

package io.jnkscli.cli

import io.jnkscli.core.config.ContextResolver
import io.jnkscli.core.config.MatchedChildJob
import io.jnkscli.core.config.ResolvedJobConfig
import io.jnkscli.core.config.ResolvedJobTarget
import io.jnkscli.core.config.ResolvedProfileConfig
import io.jnkscli.core.config.TriggerSafetyEvaluator
import io.jnkscli.core.model.ChangeRequestInfo
import io.jnkscli.core.model.GitContext
import io.jnkscli.core.model.JenkinsJobPath
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.requireUsage
import io.jnkscli.core.text.PercentCodec
import io.jnkscli.core.text.nullIfBlank
import io.jnkscli.jenkins.JenkinsQueryApi
import io.jnkscli.jenkins.JobInspection

private data class ChildSelection(
    val child: String,
    val isChangeRequest: Boolean,
    val changeRequest: ChangeRequestInfo?,
)

internal data class TriggerTargetResolutionOptions(
    val explicitBranch: String?,
    val gitContext: GitContext?,
    val useUpstream: Boolean,
    val branchJob: Boolean,
)

/**
 * Resolves the canonical Jenkins job path, configured job entry, and canonical branch/child name
 * directly from Jenkins' `getJobDetails` response (`TRIGGER-04`, `TRIGGER-06`, `TRIGGER-07`):
 * - Prevents case-variant bypasses (`mb:MAIN` resolves to canonical `main`).
 * - Prevents alternate path shapes (`-j Platform/CI-Service-A/main`, `-j Platform/Test -b Service-A-E2E`,
 *   `-j platform/service-a-e2e`) from evading `triggerable: false` or branch/param guards.
 */
@Spec("TRIGGER-04", "TRIGGER-06", "TRIGGER-07")
internal object TriggerTargetResolver {
    suspend fun resolve(
        queries: JenkinsQueryApi,
        profile: ResolvedProfileConfig,
        initialJob: ResolvedJobTarget,
        options: TriggerTargetResolutionOptions,
    ): CanonicalTriggerTarget {
        val parentDetails = queries.getJobDetails(initialJob.jenkinsPath)
        val canonicalParentPath = parentDetails.fullName.trim('/')

        if (!parentDetails.isMultibranch && options.explicitBranch == null) {
            return resolveStandaloneOrDirectChild(queries, profile, parentDetails, canonicalParentPath)
        }

        val requestedBranch =
            ContextResolver.resolveBranch(
                explicitBranch = options.explicitBranch,
                gitContext = options.gitContext,
                useUpstream = options.useUpstream,
            )
        val selection = selectMultibranchChild(parentDetails, requestedBranch, options.branchJob)
        val childDetails = queries.getJobDetails(canonicalParentPath, child = selection.child)
        return resolveSelectedChild(profile, initialJob, parentDetails, canonicalParentPath, selection, childDetails)
    }

    private fun resolveSelectedChild(
        profile: ResolvedProfileConfig,
        initialJob: ResolvedJobTarget,
        parentDetails: JobInspection,
        canonicalParentPath: String,
        selection: ChildSelection,
        childDetails: JobInspection,
    ): CanonicalTriggerTarget {
        val canonicalChildFullPath = childDetails.fullName.trim('/')
        // TRIGGER-07: a multibranch project or folder container can never be a direct trigger target.
        requireBuildableJob(childDetails, canonicalChildFullPath)

        // TRIGGER-06 / TRIGGER-07: if `<parent> -b <child>` resolves to a non-branch job
        // (e.g. a standalone job inside a folder), ALWAYS rebind to the child's own config (or null when unlisted)
        // so a configured folder never grants triggerability to unlisted children.
        val matchedFullJob = profile.findJobByAliasOrPath(canonicalChildFullPath)
        val isBranchChild = childDetails.hasBranchProperty || childDetails.changeRequest != null || parentDetails.isMultibranch
        if (!isBranchChild) {
            return CanonicalTriggerTarget(
                canonicalJob = ResolvedJobTarget(jenkinsPath = canonicalChildFullPath, configuredJob = matchedFullJob),
                child = null,
                isChangeRequest = false,
                sourceBranch = null,
                sourceBranchKnown = true,
                parameterDefinitions = childDetails.parameterDefinitions,
            )
        }
        // TRIGGER-07: if a specific branch child is explicitly marked triggerable:false, never let a triggerable parent shadow it.
        if (matchedFullJob != null && !matchedFullJob.triggerable) {
            TriggerSafetyEvaluator.enforceTriggerability(profile, matchedFullJob, canonicalChildFullPath)
        }

        val parentCfg = profile.findJobByAliasOrPath(canonicalParentPath) ?: initialJob.configuredJob
        val effectiveJobCfg = mergeBranchChildConfig(parentCfg, matchedFullJob)
        // TRIGGER-06: always use Jenkins' canonical child name (from childDetails.name/fullName), never the typed string.
        val canonicalChild =
            childDetails.name.nullIfBlank()?.let(PercentCodec::decodePreservingPlus)
                ?: canonicalChildFullPath.substringAfterLast('/').nullIfBlank()?.let(PercentCodec::decodePreservingPlus)
                ?: selection.child

        val cr = childDetails.changeRequest ?: selection.changeRequest
        val isCr = selection.isChangeRequest || cr != null
        val sourceBranch = if (isCr) cr?.sourceBranch else canonicalChild
        return CanonicalTriggerTarget(
            canonicalJob = ResolvedJobTarget(jenkinsPath = canonicalParentPath, configuredJob = effectiveJobCfg),
            child = canonicalChild,
            isChangeRequest = isCr,
            sourceBranch = sourceBranch,
            sourceBranchKnown = !isCr || sourceBranch != null,
            parameterDefinitions = childDetails.parameterDefinitions,
        )
    }

    private suspend fun resolveStandaloneOrDirectChild(
        queries: JenkinsQueryApi,
        profile: ResolvedProfileConfig,
        details: JobInspection,
        canonicalFullPath: String,
    ): CanonicalTriggerTarget {
        // TRIGGER-07: refuse triggering a multibranch project or folder container before any POST.
        requireBuildableJob(details, canonicalFullPath)

        // TRIGGER-06 / TRIGGER-07: a branch job is ALWAYS evaluated as `<parent>:<branch>`, whether listed in `jobs:` or not.
        // A standalone job inside a configured folder is NEVER treated as a branch child of that folder.
        val parentMatch = profile.findParentJobForChildPath(canonicalFullPath)
        val isBranchJob = details.hasBranchProperty || details.changeRequest != null
        val treatAsBranchChild =
            (isBranchJob && '/' in canonicalFullPath) ||
                isUnlistedChildOfConfiguredMultibranch(queries, profile, canonicalFullPath, parentMatch)
        if (treatAsBranchChild) {
            return resolveBranchChildTarget(profile, details, canonicalFullPath, parentMatch)
        }

        val matchedJob = profile.findJobByAliasOrPath(canonicalFullPath)
        return CanonicalTriggerTarget(
            canonicalJob = ResolvedJobTarget(jenkinsPath = canonicalFullPath, configuredJob = matchedJob),
            child = null,
            isChangeRequest = false,
            sourceBranch = null,
            sourceBranchKnown = true,
            parameterDefinitions = details.parameterDefinitions,
        )
    }

    private suspend fun isUnlistedChildOfConfiguredMultibranch(
        queries: JenkinsQueryApi,
        profile: ResolvedProfileConfig,
        canonicalFullPath: String,
        parentMatch: MatchedChildJob?,
    ): Boolean {
        if (parentMatch == null || profile.findJobByAliasOrPath(canonicalFullPath) != null) return false
        return queries.getJobDetails(parentMatch.parentJob.path).isMultibranch
    }

    private fun resolveBranchChildTarget(
        profile: ResolvedProfileConfig,
        details: JobInspection,
        canonicalFullPath: String,
        parentMatch: MatchedChildJob?,
    ): CanonicalTriggerTarget {
        val jobPath = JenkinsJobPath.of(canonicalFullPath)
        val canonicalParentPath = jobPath.parent?.value ?: canonicalFullPath.substringBeforeLast('/')
        val rawChildSegment = parentMatch?.childSegment ?: jobPath.leafName
        val directCfg = profile.findJobByAliasOrPath(canonicalFullPath)
        if (directCfg != null && !directCfg.triggerable) {
            TriggerSafetyEvaluator.enforceTriggerability(profile, directCfg, canonicalFullPath)
        }
        val parentCfg = parentMatch?.parentJob ?: profile.findJobByAliasOrPath(canonicalParentPath)
        val configuredJob = mergeBranchChildConfig(parentCfg, directCfg)
        val canonicalChild =
            details.name.nullIfBlank()?.let(PercentCodec::decodePreservingPlus)
                ?: PercentCodec.decodePreservingPlus(rawChildSegment)
        val cr = details.changeRequest
        val isCr = cr != null
        val sourceBranch = if (cr != null) cr.sourceBranch else canonicalChild
        return CanonicalTriggerTarget(
            canonicalJob = ResolvedJobTarget(jenkinsPath = canonicalParentPath, configuredJob = configuredJob),
            child = canonicalChild,
            isChangeRequest = isCr,
            sourceBranch = sourceBranch,
            sourceBranchKnown = !isCr || sourceBranch != null,
            parameterDefinitions = details.parameterDefinitions,
        )
    }

    private fun mergeBranchChildConfig(
        parentCfg: ResolvedJobConfig?,
        childCfg: ResolvedJobConfig?,
    ): ResolvedJobConfig? {
        if (parentCfg == null) return childCfg
        if (childCfg == null) return parentCfg
        val mergedSafety = parentCfg.safetyPolicy tightenedWith childCfg.safetyPolicy
        return parentCfg.copy(
            triggerable = parentCfg.triggerable && childCfg.triggerable,
            protectedBranches = mergedSafety.protectedBranches,
            protectedParams = mergedSafety.protectedParams,
        )
    }

    private fun requireBuildableJob(
        details: JobInspection,
        canonicalPath: String,
    ) {
        requireUsage(!details.isMultibranch && !details.isFolder) {
            "Target '$canonicalPath' is a multibranch project or folder, not a buildable job — " +
                "specify a branch or child job with <job>:<branch> or -b <branch>."
        }
    }

    private fun selectMultibranchChild(
        parentDetails: JobInspection,
        requestedBranch: String,
        branchJob: Boolean,
    ): ChildSelection {
        val directChild =
            parentDetails.children.firstOrNull { it.decodedName.equals(requestedBranch, ignoreCase = true) }
        if (directChild?.changeRequest != null) {
            return ChildSelection(directChild.decodedName, true, directChild.changeRequest)
        }
        // TRIGGER-04: default to active same-repo MR/PR job for this branch unless `--branch-job` is passed.
        if (!branchJob) {
            val crChild = RunDiscovery.findChangeRequestForBranch(parentDetails.children, requestedBranch)
            if (crChild != null) {
                return ChildSelection(crChild.decodedName, true, crChild.changeRequest)
            }
        }
        return ChildSelection(directChild?.decodedName ?: requestedBranch, false, null)
    }
}

package io.jnkscli.cli

import io.jnkscli.core.config.ContextResolver
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.requireUsage

internal const val JOB_OPTION_HELP: String = "Job alias, Jenkins path or link of a job page"
internal const val TARGET_ARG_HELP: String = "Target job ([profile@]job[:branch] or link of a job page)"
internal const val BRANCH_OPTION_HELP: String = "Branch or child job name (requires --job)"

/**
 * One job, optionally narrowed to a branch or change request, named with `-j/--job` and `-b/--branch`.
 * Unlike `run list`, the branch is never inferred from git: what is not named is not filtered.
 */
@Spec("COMMANDS-11", "COMMANDS-12")
internal data class JobTarget(
    val jenkinsPath: String,
    val displayName: String,
    val branch: String?,
) {
    val label: String
        get() = if (branch == null) displayName else "$displayName:$branch"

    // COMMANDS-07: an explicitly named job or branch that does not exist exits 14.
    fun query(
        limit: Int,
        includeQueue: Boolean = true,
    ): JobRunQuery =
        JobRunQuery(
            jenkinsJobPath = jenkinsPath,
            jobDisplayName = displayName,
            branch = branch,
            limit = limit,
            includeQueue = includeQueue,
            allowNotFound = false,
        )

    companion object {
        fun requireJobForBranch(
            job: String?,
            branch: String?,
        ) = requireUsage(branch == null || job != null) { "-b/--branch needs a job: add -j/--job" }

        fun of(selection: JobSelection): JobTarget? {
            val job = selection.target?.job ?: return null
            return ContextResolver.resolveJob(selection.profile, explicitJob = job)?.let { resolved ->
                JobTarget(jenkinsPath = resolved.jenkinsPath, displayName = resolved.displayName, branch = selection.target.child)
            }
        }
    }
}

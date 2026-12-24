package io.jnkscli.core.model

/**
 * Target syntax used by `run start` and `job params` (`NAMING-01`, `CONFIG-02`):
 * - `[<profile>@]<job>:<child>` (multibranch)
 * - `[<profile>@]<job>` (non-multibranch or job-only with branch inferred)
 * - `:<child>` (branch-only with job inferred)
 *
 * Target commands NEVER split on `#`; they split on the FIRST `:` only.
 */
@Spec("NAMING-01", "CONFIG-02")
data class Target(
    override val job: String?,
    override val child: String?,
    override val profile: String? = null,
) : JobReference {
    init {
        requireUsage(job != null || child != null) { "Target must specify a job, a child branch, or both" }
        if (profile != null) {
            IdentifierRules.validateProfileName(profile)
            requireUsage(job != null) { "Target with profile prefix '$profile@' must specify a job" }
        }
        requireUsage(job == null || job.isNotBlank()) { "Target job cannot be blank" }
        requireUsage(child == null || child.isNotBlank()) { "Target child cannot be blank" }
    }

    override fun withoutProfile(): Target = if (profile == null) this else copy(profile = null)

    override fun canonical(): String = format()

    fun format(): String {
        val prefix = if (profile != null) "$profile@" else ""
        return when {
            job != null && child != null -> "$prefix$job:$child"
            job != null -> "$prefix$job"
            else -> ":$child"
        }
    }

    override fun toString(): String = format()

    companion object {
        fun parse(raw: String): Target {
            val trimmed = raw.trim()
            requireUsage(trimmed.isNotEmpty()) { "Target cannot be empty" }
            val (rawJobPart, childPart) = splitBranchChild(trimmed, raw)
            val (profile, job) = splitOptionalProfile(rawJobPart, raw)
            return Target(job = job, child = childPart, profile = profile)
        }

        private fun splitBranchChild(
            trimmed: String,
            raw: String,
        ): Pair<String, String?> {
            val colonIdx = trimmed.indexOf(':')
            if (colonIdx == -1) return trimmed to null
            val childPart = trimmed.substring(colonIdx + 1)
            requireUsage(childPart.isNotEmpty()) { "Invalid target '$raw': missing child name after ':'" }
            return trimmed.substring(0, colonIdx) to childPart
        }

        private fun splitOptionalProfile(
            rawJobPart: String,
            raw: String,
        ): Pair<String?, String?> {
            val atIdx = IdentifierRules.profileSeparatorIndex(rawJobPart)
            if (atIdx < 0) return null to rawJobPart.ifEmpty { null }
            val profilePart = rawJobPart.substring(0, atIdx)
            val jobPart = rawJobPart.substring(atIdx + 1)
            requireUsage(profilePart.isNotEmpty() && jobPart.isNotEmpty()) {
                "Invalid target '$raw': expected [<profile>@]<job>[:<child>]"
            }
            return IdentifierRules.validateProfileName(profilePart) to jobPart
        }
    }
}

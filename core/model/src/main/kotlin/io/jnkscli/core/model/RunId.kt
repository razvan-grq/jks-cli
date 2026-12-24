package io.jnkscli.core.model

/**
 * Distinguishes a concrete Jenkins build number (`#42`) from a pending queue item (`#q901`) (`NAMING-01`).
 */
@Spec("NAMING-01")
sealed interface RunRef {
    fun format(): String

    data class BuildNumber(
        val number: Int,
    ) : RunRef {
        init {
            if (number <= 0) {
                throw UsageException("Build number must be a positive integer, got $number")
            }
        }

        override fun format(): String = "#$number"

        override fun toString(): String = format()
    }

    data class QueueId(
        val id: Long,
    ) : RunRef {
        init {
            if (id <= 0L) {
                throw UsageException("Queue ID must be a positive integer, got $id")
            }
        }

        override fun format(): String = "#q$id"

        override fun toString(): String = format()
    }
}

/**
 * Canonical run identifier (`NAMING-01`):
 * - Multibranch: `<job>:<child>#<number>` or `<job>:<child>#q<queue-id>`
 * - Non-multibranch: `<job>#<number>` or `<job>#q<queue-id>`
 * - Optional cross-profile prefix: `<profile>@<run-id>`
 *
 * Strict parsing order:
 * 1. Split on the LAST `#` (`<left>` + `#<number|q-id>`)
 * 2. Split `<left>` on the FIRST `:` (`<profile-and-job>` + `<child>`)
 * 3. Split `<profile-and-job>` on `@` for optional explicit profile prefix
 */
@Spec("NAMING-01")
data class RunId(
    override val profile: String? = null,
    override val job: String,
    override val child: String? = null,
    val ref: RunRef,
) : JobReference {
    init {
        if (profile != null) {
            IdentifierRules.validateProfileName(profile)
        }
        if (job.isBlank()) {
            throw UsageException("Run ID job cannot be blank")
        }
        if (child != null && child.isBlank()) {
            throw UsageException("Run ID child cannot be blank")
        }
    }

    override fun withoutProfile(): RunId = if (profile == null) this else copy(profile = null)

    override fun canonical(): String =
        buildString {
            if (profile != null) {
                append(profile)
                append('@')
            }
            append(job)
            if (child != null) {
                append(':')
                append(child)
            }
            append(ref.format())
        }

    override fun toString(): String = canonical()

    companion object {
        fun parse(raw: String): RunId {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                throw UsageException("Run ID cannot be empty")
            }
            val (left, ref) = splitRunRef(trimmed, raw)
            val (profileAndJob, child) = splitBranchChild(left, raw)
            val (profile, job) = splitProfileAndJob(profileAndJob, raw)
            if (job.isBlank()) {
                throw UsageException("Invalid run ID '$raw': missing job name")
            }
            return RunId(profile = profile, job = job, child = child, ref = ref)
        }

        private fun splitRunRef(
            trimmed: String,
            raw: String,
        ): Pair<String, RunRef> {
            val hashIdx = trimmed.lastIndexOf('#')
            if (hashIdx <= 0 || hashIdx == trimmed.lastIndex) {
                throw UsageException(
                    "Invalid run ID '$raw': expected '<job>[:<child>]#<number|q<id>>'",
                )
            }
            val left = trimmed.substring(0, hashIdx)
            val ref = parseRef(trimmed.substring(hashIdx + 1), raw)
            return left to ref
        }

        private fun splitBranchChild(
            left: String,
            raw: String,
        ): Pair<String, String?> {
            val colonIdx = left.indexOf(':')
            if (colonIdx == -1) return left to null
            val childPart = left.substring(colonIdx + 1)
            if (childPart.isEmpty()) {
                throw UsageException("Invalid run ID '$raw': missing child name after ':'")
            }
            return left.substring(0, colonIdx) to childPart
        }

        private fun splitProfileAndJob(
            profileAndJob: String,
            raw: String,
        ): Pair<String?, String> {
            val atIdx = IdentifierRules.profileSeparatorIndex(profileAndJob)
            if (atIdx == -1) return null to profileAndJob
            if (IdentifierRules.profileSeparatorIndex(profileAndJob.substring(atIdx + 1)) != -1) {
                throw UsageException("Invalid run ID '$raw': multiple '@' profile separators")
            }
            val profilePart = profileAndJob.substring(0, atIdx)
            if (profilePart.isEmpty()) {
                throw UsageException("Invalid run ID '$raw': missing profile name before '@'")
            }
            val validatedProfile = IdentifierRules.validateProfileName(profilePart)
            return validatedProfile to profileAndJob.substring(atIdx + 1)
        }

        private fun parseRef(
            refStr: String,
            raw: String,
        ): RunRef =
            if (refStr.startsWith("q")) {
                val id =
                    refStr.substring(1).toLongOrNull()
                        ?: throw UsageException("Invalid queue ID in run ID '$raw': expected '#q<positive-integer>'")
                RunRef.QueueId(id)
            } else {
                val number =
                    refStr.toIntOrNull()
                        ?: throw UsageException("Invalid build number in run ID '$raw': expected '#<positive-integer>' or '#q<id>'")
                RunRef.BuildNumber(number)
            }
    }
}

package io.jkscli.core.model

import io.jkscli.core.text.AsciiTables
import io.jkscli.core.text.PathNormalizer
import io.jkscli.core.text.PercentCodec

@Spec("CONFIG-03", "NAMING-01")
object IdentifierRules {
    fun isValidName(name: String): Boolean = AsciiTables.isIdentifier(name)

    fun validateProfileName(name: String): String {
        if (!isValidName(name)) {
            throw UsageException(
                "Invalid profile name '$name': must match [a-zA-Z0-9._-]+",
            )
        }
        if (name.endsWith(".aliases", ignoreCase = true)) {
            throw UsageException(
                "Invalid profile name '$name': names ending in '.aliases' are reserved for companion alias files",
            )
        }
        return name
    }

    fun validateJobAlias(alias: String): String {
        if (!isValidName(alias)) {
            throw UsageException(
                "Invalid job alias '$alias': must match [a-zA-Z0-9._-]+",
            )
        }
        return alias
    }
}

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
    val job: String?,
    val child: String?,
    val profile: String? = null,
) {
    init {
        if (job == null && child == null) {
            throw UsageException("Target must specify a job, a child branch, or both")
        }
        if (profile != null) {
            IdentifierRules.validateProfileName(profile)
            if (job == null) {
                throw UsageException("Target with profile prefix '$profile@' must specify a job")
            }
        }
        if (job != null && job.isBlank()) {
            throw UsageException("Target job cannot be blank")
        }
        if (child != null && child.isBlank()) {
            throw UsageException("Target child cannot be blank")
        }
    }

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
            if (trimmed.isEmpty()) {
                throw UsageException("Target cannot be empty")
            }

            val colonIdx = trimmed.indexOf(':')
            val rawJobPart: String
            val childPart: String?
            if (colonIdx == -1) {
                rawJobPart = trimmed
                childPart = null
            } else {
                rawJobPart = trimmed.substring(0, colonIdx)
                childPart = trimmed.substring(colonIdx + 1)
                if (childPart.isEmpty()) {
                    throw UsageException("Invalid target '$raw': missing child name after ':'")
                }
            }

            val atIdx = rawJobPart.indexOf('@')
            if (atIdx >= 0) {
                val profilePart = rawJobPart.substring(0, atIdx)
                val jobPart = rawJobPart.substring(atIdx + 1)
                if (profilePart.isEmpty() || jobPart.isEmpty()) {
                    throw UsageException("Invalid target '$raw': expected [<profile>@]<job>[:<child>]")
                }
                return Target(
                    job = jobPart,
                    child = childPart,
                    profile = IdentifierRules.validateProfileName(profilePart),
                )
            }

            return Target(
                job = rawJobPart.ifEmpty { null },
                child = childPart,
                profile = null,
            )
        }
    }
}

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
    val profile: String? = null,
    val job: String,
    val child: String? = null,
    val ref: RunRef,
) {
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

    fun withoutProfile(): RunId = if (profile == null) this else copy(profile = null)

    fun canonical(): String =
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

            val hashIdx = trimmed.lastIndexOf('#')
            if (hashIdx <= 0 || hashIdx == trimmed.lastIndex) {
                throw UsageException(
                    "Invalid run ID '$raw': expected '<job>[:<child>]#<number|q<id>>'",
                )
            }

            val left = trimmed.substring(0, hashIdx)
            val refStr = trimmed.substring(hashIdx + 1)
            val ref = parseRef(refStr, raw)

            val colonIdx = left.indexOf(':')
            val profileAndJob: String
            val child: String?
            if (colonIdx == -1) {
                profileAndJob = left
                child = null
            } else {
                profileAndJob = left.substring(0, colonIdx)
                val childPart = left.substring(colonIdx + 1)
                if (childPart.isEmpty()) {
                    throw UsageException("Invalid run ID '$raw': missing child name after ':'")
                }
                child = childPart
            }

            val atIdx = profileAndJob.indexOf('@')
            val profile: String?
            val job: String
            if (atIdx == -1) {
                profile = null
                job = profileAndJob
            } else {
                if (profileAndJob.indexOf('@', startIndex = atIdx + 1) != -1) {
                    throw UsageException("Invalid run ID '$raw': multiple '@' profile separators")
                }
                val profilePart = profileAndJob.substring(0, atIdx)
                if (profilePart.isEmpty()) {
                    throw UsageException("Invalid run ID '$raw': missing profile name before '@'")
                }
                profile = IdentifierRules.validateProfileName(profilePart)
                job = profileAndJob.substring(atIdx + 1)
            }

            if (job.isBlank()) {
                throw UsageException("Invalid run ID '$raw': missing job name")
            }

            return RunId(
                profile = profile,
                job = job,
                child = child,
                ref = ref,
            )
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

/**
 * Builds Jenkins relative API URL paths from logical folder/job paths and optional multibranch child names.
 */
@Spec("NAMING-02")
object JenkinsPathEncoder {
    fun encodePathSegment(segment: String): String = PercentCodec.encodePathSegment(segment)

    /**
     * Exact match for Jenkins `branch-api`'s `jenkins.branch.NameEncoder.encode(String)`:
     * handles `""`, `"."` (`%2E`), and `".."` (`%2E%2E`), and percent-encodes only `#`, `%`, `/`, `?`,
     * `[`, `]`, and `\` in uppercase hex, leaving all other characters (`(`, `@`, `=`, `,`, `+`,
     * spaces, non-ASCII UTF-8) unencoded in the child job's `name`.
     */
    fun encodeBranchJobName(branch: String): String = PercentCodec.encodeJenkinsBranchName(branch)

    /**
     * Encodes a multibranch child branch name into its Jenkins HTTP `/job/<segment>` path segment:
     * `encodeBranchJobName(child)` produces the Jenkins job `name` (`NameEncoder.encode`), and
     * `encodePathSegment` encodes that job name for the HTTP URL.
     */
    fun encodeMultibranchChild(child: String): String =
        encodePathSegment(encodeBranchJobName(child))

    fun jobPath(
        jenkinsJobPath: String,
        child: String? = null,
    ): String {
        val sb = StringBuilder(jenkinsJobPath.length + 32)
        PathNormalizer.forEachSegment(jenkinsJobPath, trimSegments = true) { start, end ->
            if (sb.isNotEmpty()) sb.append('/')
            sb.append("job/")
            sb.append(encodePathSegment(jenkinsJobPath.substring(start, end)))
        }
        if (sb.isEmpty()) {
            throw UsageException("Jenkins job path cannot be empty")
        }
        if (child != null) {
            sb.append("/job/")
            sb.append(encodeMultibranchChild(child))
        }
        return sb.toString()
    }

    fun buildPath(
        jenkinsJobPath: String,
        child: String? = null,
        buildNumber: Int,
    ): String = "${jobPath(jenkinsJobPath, child)}/$buildNumber"

    fun queueItemPath(queueId: Long): String = "queue/item/$queueId"
}

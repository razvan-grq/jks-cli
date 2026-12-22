package io.jnkscli.core.model

import io.jnkscli.core.text.PathNormalizer
import io.jnkscli.core.text.PercentCodec

/**
 * Builds Jenkins relative API URL paths from logical folder/job paths and optional multibranch child names
 * (`NAMING-02`).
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

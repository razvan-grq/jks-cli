package io.jnkscli.core.model

import io.jnkscli.core.text.PercentCodec

data class UpstreamBuildKey(
    val number: Int,
    val expectedProjects: Set<String>,
)

/**
 * Pure domain logic for upstream/downstream run linking (`COMMANDS-01`, `COMMANDS-02`) and
 * deterministic newest-first run ordering (`COMMANDS-01`).
 *
 * Shared across `:jenkins` and `:cli` so contract tests and production commands always exercise
 * the same `%XX` decoding and multibranch `NameEncoder` child-matching rules.
 */
@Spec("COMMANDS-01", "COMMANDS-02", "TRIGGER-04")
object DownstreamMatcher {
    fun upstreamKey(
        jobPath: JenkinsJobPath,
        child: String?,
        number: Int,
    ): UpstreamBuildKey = UpstreamBuildKey(number, buildUpstreamProjectKeys(jobPath, child))

    fun buildUpstreamProjectKeys(
        jobPath: JenkinsJobPath,
        child: String?,
    ): Set<String> {
        val cleanJob = jobPath.value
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

    fun normalizeUpstreamProject(raw: String): String =
        PercentCodec.decodePreservingPlus(JenkinsJobPath.of(raw).value)

    infix fun RunSummary.triggeredBy(parent: UpstreamBuildKey): Boolean =
        causes.any { cause ->
            val project = cause.upstreamProject
            cause.kind == CauseKind.UPSTREAM &&
                cause.upstreamBuild == parent.number &&
                project != null &&
                normalizeUpstreamProject(project) in parent.expectedProjects
        }

    fun findDownstreamRuns(
        parentJobPath: String,
        parentNumber: Int,
        candidates: Collection<RunSummary>,
        parentChild: String? = null,
        jobPathForCandidate: (RunSummary) -> String = RunSummary::job,
    ): List<DownstreamRunRef> {
        val parentKey = upstreamKey(JenkinsJobPath.of(parentJobPath), parentChild, parentNumber)
        return candidates.mapNotNull { candidate ->
            val buildNumber = candidate.number ?: return@mapNotNull null
            if (!(candidate triggeredBy parentKey)) {
                null
            } else {
                DownstreamRunRef(
                    runId = candidate.runId,
                    jobPath = jobPathForCandidate(candidate),
                    number = buildNumber,
                    status = candidate.status,
                    url = candidate.url,
                )
            }
        }
    }

    fun sortNewestFirst(runs: List<RunSummary>): List<RunSummary> =
        runs.sortedWith(
            compareByDescending<RunSummary> { it.status == RunStatus.QUEUED }
                .thenByDescending { it.timestampMillis ?: Long.MIN_VALUE }
                .thenByDescending { it.number ?: Int.MIN_VALUE }
                .thenByDescending { it.queueId ?: Long.MIN_VALUE },
        )
}

package io.jnkscli.core.model

import io.jnkscli.core.text.PathNormalizer
import io.jnkscli.core.text.PercentCodec
import java.net.URI

private data class MatchedQueueJob(
    val jobAlias: String,
    val child: String?,
)

/**
 * Matches Jenkins queue items (`task.url`) strictly against configured jobs and requested
 * `<job>[:<child>]#q<id>` targets (`COMMANDS-03`).
 */
@Spec("COMMANDS-03")
object QueueTaskMatcher {
    /**
     * Verifies that a queue item's `task.url` matches the `<job>[:<child>]` named by the user
     * in `<job>[:<child>]#q<id>` (`COMMANDS-03`).
     */
    fun verifyQueueItemMatchesJob(
        item: QueueItem,
        jenkinsJobPath: String,
        child: String?,
        baseUrl: String,
    ) {
        val taskUrl = item.jobUrl ?: return
        val relPath = extractRelativePath(taskUrl, baseUrl)
        val expectedPrefix = "/${JenkinsPathEncoder.jobPath(jenkinsJobPath)}"
        val matches =
            when {
                relPath == null -> false
                child == null -> relPath == expectedPrefix
                relPath.startsWith("$expectedPrefix/job/") -> {
                    val rawChild = relPath.removePrefix("$expectedPrefix/job/")
                    '/' !in rawChild && decodeBranchSegment(rawChild) == child
                }
                else -> false
            }
        requireUsage(matches) {
            val expectedLabel = if (child != null) "$jenkinsJobPath:$child" else jenkinsJobPath
            "Queue item #q${item.id} belongs to '$taskUrl', not requested job '$expectedLabel'"
        }
    }

    fun queueItemToRunSummary(
        item: QueueItem,
        profileName: String,
        jobs: ConfiguredJobLookup,
        baseUrl: String,
    ): RunSummary? {
        val taskUrl = item.jobUrl ?: return null
        val matched = matchConfiguredJobFromUrl(taskUrl, jobs, baseUrl) ?: return null
        val runId =
            RunId(
                profile = null,
                job = matched.jobAlias,
                child = matched.child,
                ref = RunRef.QueueId(item.id),
            ).canonical()
        return RunSummary(
            profile = profileName,
            runId = runId,
            job = matched.jobAlias,
            child = matched.child,
            number = null,
            queueId = item.id,
            status = RunStatus.QUEUED,
            url = taskUrl,
            timestampMillis = item.inQueueSinceMillis,
            durationMillis = null,
            estimatedDurationMillis = null,
            causes = item.causes,
        )
    }

    /**
     * Matches a queue item's `task.url` against configured jobs strictly from the root path after [baseUrl]
     * (`COMMANDS-03`: prevents `/job/Service` from accidentally matching `/job/Folder/job/Service`).
     */
    private fun matchConfiguredJobFromUrl(
        taskUrl: String,
        jobs: ConfiguredJobLookup,
        baseUrl: String,
    ): MatchedQueueJob? {
        val relPath = extractRelativePath(taskUrl, baseUrl) ?: return null
        val configured = jobs.configuredJobRefs()
        configured
            .firstOrNull { relPath == "/${JenkinsPathEncoder.jobPath(it.path)}" }
            ?.let { return MatchedQueueJob(it.alias, null) }

        for (job in configured) {
            val prefix = "/${JenkinsPathEncoder.jobPath(job.path)}/job/"
            if (!relPath.startsWith(prefix)) continue
            val rawChild = relPath.removePrefix(prefix)
            if ('/' !in rawChild && rawChild.isNotEmpty()) {
                return MatchedQueueJob(job.alias, decodeBranchSegment(rawChild))
            }
        }
        return null
    }

    private fun extractRelativePath(
        taskUrl: String,
        baseUrl: String,
    ): String? {
        val basePath = runCatching { URI(baseUrl.trimEnd('/')).rawPath.orEmpty().trimEnd('/') }.getOrDefault("")
        val rawTaskPath =
            if ("://" in taskUrl) {
                runCatching { URI(taskUrl).rawPath }.getOrNull() ?: return null
            } else {
                "/" + taskUrl.trimStart('/')
            }.trimEnd('/')

        // COMMANDS-03: strip matching baseUrl path prefix when present; never fall back to substring
        // `/job/` search when the task URL is on the same origin (or relative) with a non-matching context path.
        val stripped = if (basePath.isNotEmpty()) PathNormalizer.stripContextPathPrefix(rawTaskPath, basePath) else null
        if (stripped == null && isContextPathMismatch(taskUrl, rawTaskPath, baseUrl, basePath)) return null
        return when {
            stripped != null && stripped.startsWith('/') -> stripped
            rawTaskPath.startsWith("/job/") -> rawTaskPath
            else -> rawTaskPath.indexOf("/job/").takeIf { it >= 0 }?.let(rawTaskPath::substring)
        }
    }

    private fun isContextPathMismatch(
        taskUrl: String,
        rawTaskPath: String,
        baseUrl: String,
        basePath: String,
    ): Boolean {
        if (rawTaskPath.startsWith("/job/") && basePath.isEmpty()) return false
        if ("://" !in taskUrl) return true
        return runCatching { Origin.parse(taskUrl) == Origin.parse(baseUrl) }.getOrDefault(false)
    }

    private fun decodeBranchSegment(rawChild: String): String {
        val once = PercentCodec.decodePreservingPlus(rawChild)
        return PercentCodec.decodePreservingPlus(once)
    }
}

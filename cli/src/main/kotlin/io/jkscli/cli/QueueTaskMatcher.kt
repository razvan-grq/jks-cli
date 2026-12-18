package io.jkscli.cli

import io.jkscli.core.config.ResolvedProfileConfig
import io.jkscli.core.model.JenkinsPathEncoder
import io.jkscli.core.model.QueueItem
import io.jkscli.core.model.RunId
import io.jkscli.core.model.RunRef
import io.jkscli.core.model.RunStatus
import io.jkscli.core.model.RunSummary
import io.jkscli.core.model.Spec
import io.jkscli.core.model.requireUsage
import io.jkscli.core.text.PercentCodec
import java.net.URI

/**
 * Matches Jenkins queue items (`task.url`) strictly against configured jobs and requested
 * `<job>[:<child>]#q<id>` targets (`COMMANDS-03`).
 */
@Spec("COMMANDS-03")
internal object QueueTaskMatcher {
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
        profile: ResolvedProfileConfig,
        baseUrl: String = profile.url,
    ): RunSummary? {
        val taskUrl = item.jobUrl ?: return null
        val (jobAlias, child) = matchConfiguredJobFromUrl(taskUrl, profile, baseUrl) ?: return null
        val runId =
            RunId(
                profile = null,
                job = jobAlias,
                child = child,
                ref = RunRef.QueueId(item.id),
            ).canonical()
        return RunSummary(
            profile = profile.name,
            runId = runId,
            job = jobAlias,
            child = child,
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
        profile: ResolvedProfileConfig,
        baseUrl: String,
    ): Pair<String, String?>? {
        val relPath = extractRelativePath(taskUrl, baseUrl) ?: return null
        profile.jobs.values
            .firstOrNull { relPath == "/${JenkinsPathEncoder.jobPath(it.path)}" }
            ?.let { return it.alias to null }

        for (job in profile.jobs.values) {
            val prefix = "/${JenkinsPathEncoder.jobPath(job.path)}/job/"
            if (!relPath.startsWith(prefix)) continue
            val rawChild = relPath.removePrefix(prefix)
            if ('/' !in rawChild && rawChild.isNotEmpty()) {
                return job.alias to decodeBranchSegment(rawChild)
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
            if (taskUrl.contains("://")) {
                runCatching { URI(taskUrl).rawPath }.getOrNull() ?: return null
            } else {
                "/" + taskUrl.trimStart('/')
            }.trimEnd('/')

        // COMMANDS-03: strip matching baseUrl path prefix when present; otherwise anchor at the
        // first `/job/` segment so internal proxy prefixes (`/ci/job/...`) still match exact job
        // roots without matching nested folders (`/job/Folder/job/Service` != `/job/Service`).
        return when {
            basePath.isNotEmpty() && rawTaskPath.startsWith("$basePath/") ->
                rawTaskPath.removePrefix(basePath)
            rawTaskPath.startsWith("/job/") -> rawTaskPath
            else -> {
                val jobIdx = rawTaskPath.indexOf("/job/")
                if (jobIdx >= 0) rawTaskPath.substring(jobIdx) else null
            }
        }
    }

    private fun decodeBranchSegment(rawChild: String): String {
        val once = PercentCodec.decodePreservingPlus(rawChild)
        return PercentCodec.decodePreservingPlus(once)
    }
}

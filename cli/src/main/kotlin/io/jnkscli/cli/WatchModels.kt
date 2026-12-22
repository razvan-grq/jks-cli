package io.jnkscli.cli

import io.jnkscli.core.config.ResolvedProfileConfig
import io.jnkscli.core.model.RunId
import io.jnkscli.core.model.RunRef
import io.jnkscli.core.model.RunSummary
import io.jnkscli.core.model.WatchCompletionEvent
import java.nio.file.Path

internal const val MAX_TRANSIENT_POLL_RETRIES: Int = 2

/** `COMMANDS-07`: how long an already-reachable run may keep failing, e.g. while Jenkins restarts. */
internal const val WATCH_OUTAGE_TOLERANCE_MILLIS: Long = 10 * 60_000L
internal const val MAX_WATCH_OUTAGE_RETRIES: Long = 120L
internal const val QUEUE_HANDOFF_POLL_MILLIS: Long = 1_000L

internal data class WatchedTarget(
    val jenkinsJobPath: String,
    val jobDisplayName: String,
    val child: String?,
    var currentRef: RunRef,
    val configuredJobAlias: String? = null,
    var transientErrors: Int = 0,
    var hasBeenPolled: Boolean = false,
) {
    fun canonicalRunId(): String = RunId(null, jobDisplayName, child, currentRef).canonical()

    /**
     * A run that was never reached fails fast (wrong host, bad TLS); once a poll has succeeded, consecutive
     * failures are retried for about [WATCH_OUTAGE_TOLERANCE_MILLIS] so an outage does not end the watch.
     */
    fun maxTransientRetries(intervalMs: Long): Int =
        if (hasBeenPolled) outageRetries(intervalMs) else MAX_TRANSIENT_POLL_RETRIES

    companion object {
        fun of(
            profile: ResolvedProfileConfig,
            run: RunSummary,
        ): WatchedTarget {
            val parsed = RunId.parse(run.runId)
            val configuredJob = profile.findJobByAliasOrPath(parsed.job)
            return WatchedTarget(
                jenkinsJobPath = configuredJob?.path ?: parsed.job,
                jobDisplayName = parsed.job,
                child = parsed.child,
                currentRef = parsed.ref,
                configuredJobAlias = configuredJob?.alias,
            )
        }
    }
}

/** `COMMANDS-07`: consecutive failures to retry, about [WATCH_OUTAGE_TOLERANCE_MILLIS] at this interval. */
internal fun outageRetries(intervalMs: Long): Int =
    (WATCH_OUTAGE_TOLERANCE_MILLIS / intervalMs.coerceAtLeast(1L))
        .coerceIn(MAX_TRANSIENT_POLL_RETRIES.toLong(), MAX_WATCH_OUTAGE_RETRIES)
        .toInt()

internal data class WatchPollOptions(
    val intervalMs: Long,
    val deadlineMs: Long?,
    val saveRoot: Path?,
    val multiRunLayout: Boolean,
    val streamHumanEntries: Boolean = true,
    val onPassEvents: ((List<WatchCompletionEvent>) -> Unit)? = null,
)

/** Downstream runs of a completed target, with the reasons (if any) why the list may be incomplete. */
internal data class DownstreamDiscoveryResult(
    val runs: List<DiscoveredDownstream>,
    val warnings: List<String>,
)

internal sealed interface QueueHandoffResult {
    data class Assigned(
        val buildNumber: Int,
    ) : QueueHandoffResult

    data class StillQueued(
        val queueId: Long,
    ) : QueueHandoffResult

    data class Cancelled(
        val queueId: Long,
    ) : QueueHandoffResult
}

internal sealed interface PollTargetOutcome {
    data object Pending : PollTargetOutcome

    data class Finished(
        val entry: WatchResultEntryJson,
        val notificationEvent: WatchCompletionEvent? = null,
    ) : PollTargetOutcome
}

internal sealed interface SaveRunOutcome {
    data object NotRequested : SaveRunOutcome

    data class Saved(
        val directory: String,
    ) : SaveRunOutcome

    data class Failed(
        val errorMessage: String,
    ) : SaveRunOutcome
}

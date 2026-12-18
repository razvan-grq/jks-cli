package io.jkscli.cli

import io.jkscli.core.model.RunId
import io.jkscli.core.model.RunRef
import java.nio.file.Path

internal const val MAX_TRANSIENT_POLL_RETRIES: Int = 2
internal const val QUEUE_HANDOFF_POLL_MILLIS: Long = 1_000L

internal data class WatchedTarget(
    val jenkinsJobPath: String,
    val jobDisplayName: String,
    val child: String?,
    var currentRef: RunRef,
    var transientErrors: Int = 0,
) {
    fun canonicalRunId(): String = RunId(null, jobDisplayName, child, currentRef).canonical()
}

internal data class WatchPollOptions(
    val intervalMs: Long,
    val deadlineMs: Long?,
    val saveRoot: Path?,
    val multiRunLayout: Boolean,
    val streamHumanEntries: Boolean = true,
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

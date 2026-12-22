package io.jnkscli.cli

import io.jnkscli.core.model.QueueItem
import io.jnkscli.core.model.RunRef
import io.jnkscli.core.model.RuntimeJnksException
import io.jnkscli.core.model.Spec
import io.jnkscli.jenkins.JenkinsClient

/**
 * Waits for a Jenkins queue item (`#q<id>`) to be assigned a concrete build number, cancelled,
 * or hit the handoff timeout (`TRIGGER-05`, `COMMANDS-03`, `COMMANDS-06`).
 */
@Spec("TRIGGER-05", "COMMANDS-03", "COMMANDS-06")
internal class QueueHandoffWaiter(
    private val ctx: CliContext,
    private val client: JenkinsClient,
    private val onErr: (String) -> Unit,
) {
    suspend fun waitForQueueHandoff(
        target: WatchedTarget,
        queueId: Long,
        queueTimeoutMillis: Long,
        maxDeadlineMillis: Long? = null,
    ): QueueHandoffResult {
        if (queueTimeoutMillis == 0L) {
            return QueueHandoffResult.StillQueued(queueId)
        }
        val queueDeadlineMs = DurationParser.computeDeadlineMillis(ctx.deps.nowMillis(), queueTimeoutMillis)
        val deadlineMs = if (maxDeadlineMillis != null) minOf(queueDeadlineMs, maxDeadlineMillis) else queueDeadlineMs
        var transientErrors = 0
        while (true) {
            val (item, nextErrors) = fetchQueueItemWithRetry(target, queueId, transientErrors)
            transientErrors = nextErrors
            item?.let { evaluateHandoffItem(target, queueId, it) }?.let { return it }
            if (ctx.deps.nowMillis() >= deadlineMs) {
                return QueueHandoffResult.StillQueued(queueId)
            }
            val remaining = (deadlineMs - ctx.deps.nowMillis()).coerceAtLeast(0L)
            ctx.deps.sleepMillis(minOf(QUEUE_HANDOFF_POLL_MILLIS, remaining))
        }
    }

    private suspend fun fetchQueueItemWithRetry(
        target: WatchedTarget,
        queueId: Long,
        currentErrors: Int,
    ): Pair<QueueItem?, Int> =
        try {
            client.getQueueItem(queueId) to 0
        } catch (e: RuntimeJnksException) {
            val nextErrors = currentErrors + 1
            if (nextErrors > MAX_TRANSIENT_POLL_RETRIES) throw e
            onErr(
                "Warning: transient error polling ${TerminalSanitizer.sanitizeCell(target.canonicalRunId())} " +
                    "(retry $nextErrors/$MAX_TRANSIENT_POLL_RETRIES): ${TerminalSanitizer.sanitizeCell(e.message)}",
            )
            null to nextErrors
        }

    private fun evaluateHandoffItem(
        target: WatchedTarget,
        queueId: Long,
        item: QueueItem,
    ): QueueHandoffResult? {
        RunDiscovery.verifyQueueItemMatchesJob(
            item = item,
            jenkinsJobPath = target.jenkinsJobPath,
            child = target.child,
            baseUrl = client.config.normalizedBaseUrl,
        )
        if (item.cancelled) {
            return QueueHandoffResult.Cancelled(queueId)
        }
        val assigned = item.executableNumber ?: return null
        target.currentRef = RunRef.BuildNumber(assigned)
        return QueueHandoffResult.Assigned(assigned)
    }
}

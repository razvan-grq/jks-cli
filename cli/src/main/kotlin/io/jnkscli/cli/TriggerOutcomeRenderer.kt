package io.jnkscli.cli

import io.jnkscli.core.io.JsonCodec
import io.jnkscli.core.model.ExitCode
import io.jnkscli.core.model.RunStatus
import io.jnkscli.core.model.Spec

internal data class TriggerRenderSinks(
    val echoOut: (String) -> Unit,
    val echoMachine: (String) -> Unit,
    val echoErr: (String) -> Unit,
)

/**
 * Exhaustive renderer for [TriggerOutcome] across JSON, quiet, and human output modes (`TRIGGER-05`, `CLI-06`).
 */
@Spec("TRIGGER-05", "CLI-06")
internal object TriggerOutcomeRenderer {
    fun renderAndResolveExitCode(
        ctx: CliContext,
        outcome: TriggerOutcome,
        sinks: TriggerRenderSinks,
    ): Int =
        when (outcome) {
            is TriggerOutcome.DryRun -> {
                renderDryRun(ctx, outcome.plan, sinks)
                ExitCode.SUCCESS.code
            }

            is TriggerOutcome.AcceptedWithRefusedLocation -> {
                renderAcceptedRefusedLocation(ctx, outcome, sinks)
                ExitCode.RUNTIME_ERROR.code
            }

            is TriggerOutcome.QueuedOrStarted -> {
                val payload =
                    outcome.plan.toStartPayload(
                        runId = outcome.runId,
                        queueId = outcome.queueId,
                        number = outcome.buildNumber,
                        status = outcome.status,
                    )
                renderSimpleStartPayload(ctx, payload, sinks)
                ExitCode.SUCCESS.code
            }

            is TriggerOutcome.QueueCancelled -> {
                val payload =
                    outcome.plan.toStartPayload(
                        runId = outcome.runId,
                        queueId = outcome.queueId,
                        status = RunStatus.ABORTED,
                    )
                renderSimpleStartPayload(ctx, payload, sinks)
                ExitCode.QUEUE_CANCELLED.code
            }

            is TriggerOutcome.Watched -> {
                renderWatched(ctx, outcome, sinks)
                outcome.watchOutcome.exitCode
            }

            is TriggerOutcome.PostTriggerFailed -> {
                renderPostTriggerFailure(ctx, outcome, sinks)
                outcome.exitCode
            }
        }

    private fun renderDryRun(
        ctx: CliContext,
        plan: TriggerPlan,
        sinks: TriggerRenderSinks,
    ) {
        val payload = plan.toStartPayload(dryRun = true)
        when {
            ctx.global.json -> sinks.echoMachine(JsonCodec.encode(RunStartJson.serializer(), payload))
            ctx.global.quiet -> sinks.echoMachine(plan.target.targetLabel())
            else -> renderDryRunHuman(plan, sinks.echoOut)
        }
    }

    private fun renderDryRunHuman(
        plan: TriggerPlan,
        echoOut: (String) -> Unit,
    ) {
        val clean = TerminalSanitizer::sanitizeCell
        echoOut("Dry run (no build triggered):")
        echoOut("  Profile: ${clean(plan.profile.name)}")
        echoOut("  URL:     ${clean(plan.profile.url)}")
        echoOut("  Target:  ${clean(plan.target.targetLabel())} (${clean(plan.target.canonicalJob.jenkinsPath)})")
        if (plan.target.isChangeRequest) {
            echoOut("  MR/PR:   yes (source branch: ${clean(plan.target.sourceBranch ?: "unknown")})")
        }
        if (plan.redactedParams.isEmpty()) {
            echoOut("  Params:  (none)")
        } else {
            echoOut("  Params:")
            plan.redactedParams.forEach { (k, v) -> echoOut("    ${clean(k)}=${clean(v)}") }
        }
        if (plan.evaluation.requiresTtyConfirmation) {
            echoOut("  Note:    live trigger will prompt for interactive TTY confirmation.")
        }
    }

    private fun renderAcceptedRefusedLocation(
        ctx: CliContext,
        outcome: TriggerOutcome.AcceptedWithRefusedLocation,
        sinks: TriggerRenderSinks,
    ) {
        val safeDetail = TerminalSanitizer.sanitizeCell(outcome.detail)
        val idHint =
            outcome.runId?.let { " (${TerminalSanitizer.sanitizeCell(it)}, queue_id=${outcome.queueId})" }.orEmpty()
        sinks.echoErr("Warning: Jenkins accepted the build trigger$idHint, but its Location header was refused: $safeDetail")
        if (ctx.global.json) {
            val payload =
                outcome.plan.toStartPayload(
                    runId = outcome.runId,
                    queueId = outcome.queueId,
                    status = RunStatus.QUEUED,
                    error = outcome.detail,
                )
            sinks.echoMachine(JsonCodec.encode(RunStartJson.serializer(), payload))
        }
    }

    private fun renderWatched(
        ctx: CliContext,
        outcome: TriggerOutcome.Watched,
        sinks: TriggerRenderSinks,
    ) {
        if (!ctx.global.json) return
        val entry = outcome.watchOutcome.results.firstOrNull()
        val payload =
            outcome.plan.toStartPayload(
                runId = entry?.runId ?: outcome.fallbackRunId,
                queueId = outcome.queueId,
                number = outcome.buildNumber,
                status = entry?.status ?: outcome.fallbackStatus,
                watchResult = entry,
            )
        sinks.echoMachine(JsonCodec.encode(RunStartJson.serializer(), payload))
    }

    private fun renderPostTriggerFailure(
        ctx: CliContext,
        outcome: TriggerOutcome.PostTriggerFailed,
        sinks: TriggerRenderSinks,
    ) {
        sinks.echoErr(
            "Warning: build was already triggered (${TerminalSanitizer.sanitizeCell(outcome.runId)}, queue_id=${outcome.queueId}) " +
                "before post-trigger error: ${TerminalSanitizer.sanitizeCell(outcome.detail)}",
        )
        val payload =
            outcome.plan.toStartPayload(
                runId = outcome.runId,
                queueId = outcome.queueId,
                number = outcome.buildNumber,
                status = outcome.status,
                error = outcome.detail,
            )
        renderSimpleStartPayload(ctx, payload, sinks)
    }

    private fun renderSimpleStartPayload(
        ctx: CliContext,
        payload: RunStartJson,
        sinks: TriggerRenderSinks,
    ) {
        val runId = payload.runId.orEmpty()
        when {
            ctx.global.json -> sinks.echoMachine(JsonCodec.encode(RunStartJson.serializer(), payload))
            ctx.global.quiet -> sinks.echoMachine(runId)
            else -> sinks.echoOut("${TerminalSanitizer.sanitizeCell(runId)}  ${payload.status?.wireName ?: "queued"}")
        }
    }
}

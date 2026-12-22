package io.jnkscli.cli

import io.jnkscli.core.config.AliasExpander
import io.jnkscli.core.config.ResolvedProfileConfig
import io.jnkscli.core.config.TriggerEvaluationRequest
import io.jnkscli.core.config.TriggerSafetyEvaluator
import io.jnkscli.core.model.ExitCode
import io.jnkscli.core.model.JnksException
import io.jnkscli.core.model.RunId
import io.jnkscli.core.model.RunRef
import io.jnkscli.core.model.RunStatus
import io.jnkscli.core.model.Spec
import io.jnkscli.core.text.displayMessage
import io.jnkscli.jenkins.JenkinsClient
import io.jnkscli.jenkins.TriggerAcceptedLocationException

private data class AcceptedTrigger(
    val plan: TriggerPlan,
    val queueId: Long,
    val watched: WatchedTarget,
    val watchOptions: TriggerWatchOptions,
)

/**
 * Coordinates pre-flight safety evaluation, build trigger dispatch, queue handoff, and optional
 * `--watch`/`--save` execution, returning typed [TriggerOutcome] values (`TRIGGER-02`..`TRIGGER-07`).
 */
@Spec("TRIGGER-02", "TRIGGER-03", "TRIGGER-05", "TRIGGER-06", "TRIGGER-07")
internal object TriggerCoordinator {
    fun buildPlan(
        ctx: CliContext,
        profile: ResolvedProfileConfig,
        target: CanonicalTriggerTarget,
        aliasFlags: List<String>,
        explicitParams: List<Pair<String, String>>,
        allowProtected: Boolean,
    ): TriggerPlan {
        // TRIGGER-02: expand aliases using the canonical configured job (if resolved via alternate path shape).
        val requestedParams =
            AliasExpander.expand(
                profile = profile,
                job = target.canonicalJob.configuredJob,
                aliases = aliasFlags,
                explicitParams = explicitParams,
            )
        val evaluation =
            TriggerSafetyEvaluator.evaluate(
                TriggerEvaluationRequest(
                    profile = profile,
                    configuredJob = target.canonicalJob.configuredJob,
                    jenkinsJobPath = target.canonicalJob.jenkinsPath,
                    effectiveBranch = target.sourceBranch,
                    isChangeRequest = target.isChangeRequest,
                    changeRequestSourceKnown = target.sourceBranchKnown,
                    parameterDefinitions = target.parameterDefinitions,
                    requestedParams = requestedParams,
                    allowProtected = allowProtected,
                    hasInteractiveTty = ctx.deps.isStdinTty(),
                ),
            )
        return TriggerPlan(profile = profile, target = target, evaluation = evaluation)
    }

    suspend fun dispatchAndAwait(
        ctx: CliContext,
        client: JenkinsClient,
        plan: TriggerPlan,
        watchOptions: TriggerWatchOptions,
        onInfo: (String) -> Unit,
        onErr: (String) -> Unit,
    ): TriggerOutcome {
        // TRIGGER-06 / TRIGGER-07: POST strictly to Jenkins' canonical path and child name, never the raw typed string.
        val triggerResult =
            try {
                client.triggerBuild(
                    jenkinsJobPath = plan.target.canonicalJob.jenkinsPath,
                    child = plan.target.child,
                    params = plan.evaluation.effectiveParams,
                    hasParameterDefinitions = plan.evaluation.useBuildWithParameters,
                )
            } catch (e: TriggerAcceptedLocationException) {
                val extractedId = e.extractedQueueId
                val runId =
                    extractedId?.let {
                        RunId(null, plan.target.canonicalJob.displayName, plan.target.child, RunRef.QueueId(it)).canonical()
                    }
                return TriggerOutcome.AcceptedWithRefusedLocation(
                    plan = plan,
                    runId = runId,
                    queueId = extractedId,
                    detail = e.message,
                )
            }

        return awaitAfterAcceptance(
            ctx = ctx,
            client = client,
            plan = plan,
            queueId = triggerResult.queueId,
            watchOptions = watchOptions,
            onInfo = onInfo,
            onErr = onErr,
        )
    }

    private suspend fun awaitAfterAcceptance(
        ctx: CliContext,
        client: JenkinsClient,
        plan: TriggerPlan,
        queueId: Long,
        watchOptions: TriggerWatchOptions,
        onInfo: (String) -> Unit,
        onErr: (String) -> Unit,
    ): TriggerOutcome {
        val watched =
            WatchedTarget(
                jenkinsJobPath = plan.target.canonicalJob.jenkinsPath,
                jobDisplayName = plan.target.canonicalJob.displayName,
                child = plan.target.child,
                currentRef = RunRef.QueueId(queueId),
            )
        // TRIGGER-05: emit canonical `#q<id>` to stderr immediately after acceptance, BEFORE any wait/poll,
        // so SIGINT/SIGTERM/tool-timeout never loses the triggered run identifier in any output mode.
        onErr("Triggered ${TerminalSanitizer.sanitizeCell(watched.canonicalRunId())} (queue_id=$queueId)")

        val accepted = AcceptedTrigger(plan = plan, queueId = queueId, watched = watched, watchOptions = watchOptions)
        val poller = RunPoller(ctx = ctx, client = client, profile = plan.profile, onInfo = onInfo, onErr = onErr)
        // TRIGGER-05: once Jenkins accepted the trigger (201/303), NEVER discard the queue ID on any error path.
        return try {
            val handoff =
                poller.waitForQueueHandoff(
                    target = watched,
                    queueId = queueId,
                    queueTimeoutMillis = watchOptions.queueTimeoutMs,
                    maxDeadlineMillis = if (watchOptions.shouldWatch) watchOptions.deadlineMs else null,
                )
            resolvePostHandoff(ctx, accepted, poller, handoff, onErr)
        } catch (t: Throwable) {
            val status = if (watched.currentRef is RunRef.BuildNumber) RunStatus.RUNNING else RunStatus.QUEUED
            TriggerOutcome.PostTriggerFailed(
                plan = plan,
                runId = watched.canonicalRunId(),
                queueId = queueId,
                buildNumber = (watched.currentRef as? RunRef.BuildNumber)?.number,
                status = status,
                detail = t.displayMessage("unexpected error"),
                exitCode = (t as? JnksException)?.exitCode?.code ?: ExitCode.RUNTIME_ERROR.code,
            )
        }
    }

    private suspend fun resolvePostHandoff(
        ctx: CliContext,
        accepted: AcceptedTrigger,
        poller: RunPoller,
        handoff: QueueHandoffResult,
        onErr: (String) -> Unit,
    ): TriggerOutcome {
        val plan = accepted.plan
        val queueId = accepted.queueId
        val watched = accepted.watched
        val watchOptions = accepted.watchOptions
        if (handoff is QueueHandoffResult.Cancelled) {
            val cancelledId =
                RunId(null, plan.target.canonicalJob.displayName, plan.target.child, RunRef.QueueId(queueId)).canonical()
            return TriggerOutcome.QueueCancelled(plan = plan, runId = cancelledId, queueId = queueId)
        }

        val assignedNum = (handoff as? QueueHandoffResult.Assigned)?.buildNumber
        val runId = watched.canonicalRunId()
        val initialStatus = if (assignedNum != null) RunStatus.RUNNING else RunStatus.QUEUED
        if (!watchOptions.shouldWatch) {
            return TriggerOutcome.QueuedOrStarted(
                plan = plan,
                runId = runId,
                queueId = queueId,
                buildNumber = assignedNum,
                status = initialStatus,
            )
        }

        if (!ctx.global.json && !ctx.global.quiet) {
            onErr("Watching ${TerminalSanitizer.sanitizeCell(runId)} (${initialStatus.wireName})...")
        }
        val watchOutcome =
            poller.pollTargetsSharedLoop(
                targets = listOf(watched),
                intervalMs = watchOptions.intervalMs,
                deadlineMs = watchOptions.deadlineMs,
                saveRoot = watchOptions.saveDir,
                multiRunLayout = false,
                streamHumanEntries = !ctx.global.json,
            )
        return TriggerOutcome.Watched(
            plan = plan,
            watchOutcome = watchOutcome,
            fallbackRunId = runId,
            queueId = queueId,
            buildNumber = (watched.currentRef as? RunRef.BuildNumber)?.number ?: assignedNum,
            fallbackStatus = initialStatus,
        )
    }
}

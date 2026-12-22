package io.jnkscli.cli

import io.jnkscli.core.config.ResolvedJobTarget
import io.jnkscli.core.config.ResolvedProfileConfig
import io.jnkscli.core.config.TriggerEvaluationResult
import io.jnkscli.core.model.ParameterDefinition
import io.jnkscli.core.model.RunStatus
import java.nio.file.Path

internal data class TriggerWatchOptions(
    val queueTimeoutMs: Long,
    val shouldWatch: Boolean,
    val intervalMs: Long,
    val deadlineMs: Long?,
    val saveDir: Path?,
)

internal data class CanonicalTriggerTarget(
    val canonicalJob: ResolvedJobTarget,
    val child: String?,
    val isChangeRequest: Boolean,
    val sourceBranch: String?,
    val sourceBranchKnown: Boolean,
    val parameterDefinitions: List<ParameterDefinition>,
) {
    fun targetLabel(): String =
        if (child != null) "${canonicalJob.displayName}:$child" else canonicalJob.displayName
}

internal data class TriggerPlan(
    val profile: ResolvedProfileConfig,
    val target: CanonicalTriggerTarget,
    val evaluation: TriggerEvaluationResult,
) {
    val redactedParams: Map<String, String> = evaluation.redactedEffectiveParams()

    fun toStartPayload(
        runId: String? = null,
        queueId: Long? = null,
        number: Int? = null,
        status: RunStatus? = null,
        dryRun: Boolean = false,
        watchResult: WatchResultEntryJson? = null,
        error: String? = null,
    ): RunStartJson =
        RunStartJson(
            profile = profile.name,
            url = profile.url,
            job = target.canonicalJob.displayName,
            jenkinsPath = target.canonicalJob.jenkinsPath,
            child = target.child,
            changeRequest = target.isChangeRequest,
            sourceBranch = target.sourceBranch,
            dryRun = dryRun,
            runId = runId,
            queueId = queueId,
            number = number,
            status = status,
            parameters = redactedParams,
            warnings = evaluation.warnings,
            watchResult = watchResult,
            error = error,
        )
}

internal sealed interface TriggerOutcome {
    data class DryRun(
        val plan: TriggerPlan,
    ) : TriggerOutcome

    data class AcceptedWithRefusedLocation(
        val plan: TriggerPlan,
        val runId: String?,
        val queueId: Long?,
        val detail: String,
    ) : TriggerOutcome

    data class QueuedOrStarted(
        val plan: TriggerPlan,
        val runId: String,
        val queueId: Long,
        val buildNumber: Int?,
        val status: RunStatus,
    ) : TriggerOutcome

    data class QueueCancelled(
        val plan: TriggerPlan,
        val runId: String,
        val queueId: Long,
    ) : TriggerOutcome

    data class Watched(
        val plan: TriggerPlan,
        val watchOutcome: RunWatchJson,
        val fallbackRunId: String,
        val queueId: Long,
        val buildNumber: Int?,
        val fallbackStatus: RunStatus,
    ) : TriggerOutcome

    data class PostTriggerFailed(
        val plan: TriggerPlan,
        val runId: String,
        val queueId: Long,
        val buildNumber: Int?,
        val status: RunStatus,
        val detail: String,
        val exitCode: Int,
    ) : TriggerOutcome
}

package io.jkscli.cli

import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import io.jkscli.core.config.AliasExpander
import io.jkscli.core.config.ContextResolver
import io.jkscli.core.config.ResolvedJobTarget
import io.jkscli.core.config.ResolvedProfileConfig
import io.jkscli.core.config.TriggerEvaluationRequest
import io.jkscli.core.config.TriggerEvaluationResult
import io.jkscli.core.config.TriggerSafetyEvaluator
import io.jkscli.core.io.JsonCodec
import io.jkscli.core.model.ChangeRequestInfo
import io.jkscli.core.model.ExitCode
import io.jkscli.core.model.GitContext
import io.jkscli.core.model.JksException
import io.jkscli.core.model.ParameterDefinition
import io.jkscli.core.model.RunId
import io.jkscli.core.model.RunRef
import io.jkscli.core.model.RunStatus
import io.jkscli.core.model.SafetyException
import io.jkscli.core.model.Spec
import io.jkscli.core.model.UsageException
import io.jkscli.core.text.PercentCodec
import io.jkscli.jenkins.JenkinsClient
import io.jkscli.jenkins.JobInspection
import io.jkscli.jenkins.RunArchiver
import io.jkscli.jenkins.TriggerAcceptedLocationException
import kotlinx.coroutines.runBlocking
import java.nio.file.Path

private data class ResolvedTriggerTarget(
    val canonicalJob: ResolvedJobTarget,
    val child: String?,
    val isChangeRequest: Boolean,
    val sourceBranch: String?,
    val sourceBranchKnown: Boolean,
    val parameterDefinitions: List<ParameterDefinition>,
)

/**
 * Triggers a Jenkins build with canonical Jenkins identity resolution, alias expansion,
 * live parameter schema validation, MR/PR default targeting, safety guards, `--dry-run`,
 * queue-to-build handoff (supporting `201` & `303`), and optional `--watch`/`--save`
 * (`TRIGGER-02`..`TRIGGER-07`).
 */
@Spec("TRIGGER-02", "TRIGGER-03", "TRIGGER-04", "TRIGGER-05", "TRIGGER-06", "TRIGGER-07", "CLI-06")
class RunStartCommand : JksSubcommand(name = "start") {
    private val targetArg by argument(name = "target", help = "Target job ([profile@]job[:branch])").optional()
    private val jobFlag by option("-j", "--job", help = "Job alias or Jenkins path")
    private val branchFlag by option("-b", "--branch", help = "Branch or child job name")
    private val upstream by option("--upstream", help = "Use git upstream tracking branch (@{u})").flag()
    private val aliasFlags by option("-a", "--alias", help = "Parameter alias bundle (repeatable)").multiple()
    private val paramFlags by option("-p", "--param", help = "Explicit parameter override KEY=VALUE (repeatable)").multiple()
    private val dryRun by option("--dry-run", help = "Validate and print resolved parameters without triggering").flag()
    private val allowProtected by option("--allow-protected", help = "Override protected branch/parameter guards").flag()
    private val branchJob by option("--branch-job", help = "Target branch job directly even when an MR/PR job exists").flag()
    private val queueTimeoutRaw by option("--queue-timeout", help = "Max time to wait for queue-to-build handoff (default 30s)").default("30s")
    private val watch by option("--watch", help = "Watch the triggered run until completion").flag()
    private val saveDir by option("--save", help = "Watch and save the completed run to this directory")
    private val intervalRaw by option("--interval", help = "Poll interval when using --watch/--save (default 20s)").default("20s")
    private val timeoutRaw by option("--timeout", help = "Maximum watch duration when using --watch/--save")

    override fun run() {
        val ctx = effectiveContext()
        val queueTimeoutMs = DurationParser.parseNonNegativeMillis(queueTimeoutRaw)
        val shouldWatch = watch || saveDir != null
        val watchIntervalMs = validateWatchInterval(ctx)
        val watchDeadlineMs =
            timeoutRaw?.let {
                DurationParser.computeDeadlineMillis(ctx.deps.nowMillis(), DurationParser.parseMillis(it))
            }

        val explicitParams = AliasExpander.parseParamSpecs(paramFlags)
        val parsedTarget = ContextResolver.parseTargetOrFlags(targetArg, jobFlag, branchFlag)
        if (parsedTarget?.profile != null && ctx.global.profile != null && parsedTarget.profile != ctx.global.profile) {
            throw UsageException(
                "Conflicting profiles: target specifies '${parsedTarget.profile}@' but -P/--profile specifies '${ctx.global.profile}'",
            )
        }
        val profile = ctx.resolveProfile(explicitOverride = parsedTarget?.profile)
        val gitContext = ctx.gitContext()
        if (!upstream && parsedTarget?.child == null) {
            ctx.emitUpstreamWarningIfNeeded(this)
        }
        val initialJob =
            ContextResolver.resolveJob(profile, explicitJob = parsedTarget?.job, gitContext = gitContext)
                ?: throw UsageException(
                    "No target job resolved. Pass a target, -j/--job, or run inside a git repo matching 'repo_match'.",
                )

        // TRIGGER-07: fast-fail allowlist / triggerable:false BEFORE any Jenkins HTTP call.
        TriggerSafetyEvaluator.enforceTriggerability(profile, initialJob.configuredJob, initialJob.jenkinsPath)

        // IO-04: validate `--save` target BEFORE any trigger POST (exit 10 on symlink, non-dir, or non-empty dir).
        saveDir?.let { RunArchiver.checkSaveTarget(Path.of(it), expectedRunId = null) }

        ctx.openClient(profile).use { client ->
            runBlocking {
                executeStart(
                    ctx = ctx,
                    client = client,
                    profile = profile,
                    initialJob = initialJob,
                    explicitBranch = parsedTarget?.child,
                    gitContext = gitContext,
                    explicitParams = explicitParams,
                    queueTimeoutMs = queueTimeoutMs,
                    shouldWatch = shouldWatch,
                    watchIntervalMs = watchIntervalMs,
                    watchDeadlineMs = watchDeadlineMs,
                )
            }
        }
    }

    private fun validateWatchInterval(ctx: CliContext): Long {
        val intervalMs = DurationParser.parseMillis(intervalRaw)
        if (intervalMs < ctx.deps.minPollIntervalMillis) {
            throw UsageException(
                "Poll interval '$intervalRaw' is below the safe minimum of ${DurationParser.formatMillis(ctx.deps.minPollIntervalMillis)} (API-03)",
            )
        }
        return intervalMs
    }

    private suspend fun executeStart(
        ctx: CliContext,
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        initialJob: ResolvedJobTarget,
        explicitBranch: String?,
        gitContext: GitContext?,
        explicitParams: List<Pair<String, String>>,
        queueTimeoutMs: Long,
        shouldWatch: Boolean,
        watchIntervalMs: Long,
        watchDeadlineMs: Long?,
    ) {
        val resolvedTarget = resolveCanonicalTriggerTarget(client, profile, initialJob, explicitBranch, gitContext)
        val targetJob = resolvedTarget.canonicalJob

        // TRIGGER-02: expand aliases using the canonical configured job (if resolved via alternate path shape).
        val requestedParams =
            AliasExpander.expand(
                profile = profile,
                job = targetJob.configuredJob,
                aliases = aliasFlags,
                explicitParams = explicitParams,
            )

        val evaluation =
            TriggerSafetyEvaluator.evaluate(
                TriggerEvaluationRequest(
                    profile = profile,
                    configuredJob = targetJob.configuredJob,
                    jenkinsJobPath = targetJob.jenkinsPath,
                    targetBranch = resolvedTarget.sourceBranch,
                    isChangeRequest = resolvedTarget.isChangeRequest,
                    changeRequestSourceKnown = resolvedTarget.sourceBranchKnown,
                    parameterDefinitions = resolvedTarget.parameterDefinitions,
                    requestedParams = requestedParams,
                    allowProtected = allowProtected,
                    hasInteractiveTty = ctx.deps.isStdoutTty(),
                ),
            )
        evaluation.warnings.forEach { echo(it, err = true) }

        val redactedParams = evaluation.redactedEffectiveParams()
        if (dryRun) {
            renderDryRun(ctx, profile, targetJob, resolvedTarget, evaluation, redactedParams)
            return
        }

        if (evaluation.requiresTtyConfirmation) {
            confirmProtectedTrigger(ctx, targetJob, resolvedTarget, evaluation)
        }

        // TRIGGER-06 / TRIGGER-07: POST strictly to Jenkins' canonical path and child name, never the raw typed string.
        val triggerResult = executeTriggerPost(ctx, client, profile, targetJob, resolvedTarget, evaluation, redactedParams)
        awaitAndFinishTrigger(
            ctx = ctx,
            client = client,
            profile = profile,
            targetJob = targetJob,
            resolvedTarget = resolvedTarget,
            evaluation = evaluation,
            redactedParams = redactedParams,
            queueId = triggerResult.queueId,
            queueTimeoutMs = queueTimeoutMs,
            shouldWatch = shouldWatch,
            watchIntervalMs = watchIntervalMs,
            watchDeadlineMs = watchDeadlineMs,
        )
    }

    private suspend fun executeTriggerPost(
        ctx: CliContext,
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        targetJob: ResolvedJobTarget,
        resolvedTarget: ResolvedTriggerTarget,
        evaluation: TriggerEvaluationResult,
        redactedParams: Map<String, String>,
    ): io.jkscli.core.model.TriggerResult =
        try {
            client.triggerBuild(
                jenkinsJobPath = targetJob.jenkinsPath,
                child = resolvedTarget.child,
                params = evaluation.effectiveParams,
                hasParameterDefinitions = evaluation.useBuildWithParameters,
            )
        } catch (e: TriggerAcceptedLocationException) {
            handleAcceptedTriggerLocationError(
                ctx = ctx,
                profile = profile,
                targetJob = targetJob,
                resolvedTarget = resolvedTarget,
                evaluation = evaluation,
                redactedParams = redactedParams,
                error = e,
            )
        }

    private suspend fun awaitAndFinishTrigger(
        ctx: CliContext,
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        targetJob: ResolvedJobTarget,
        resolvedTarget: ResolvedTriggerTarget,
        evaluation: TriggerEvaluationResult,
        redactedParams: Map<String, String>,
        queueId: Long,
        queueTimeoutMs: Long,
        shouldWatch: Boolean,
        watchIntervalMs: Long,
        watchDeadlineMs: Long?,
    ) {
        val watched =
            WatchedTarget(
                jenkinsJobPath = targetJob.jenkinsPath,
                jobDisplayName = targetJob.displayName,
                child = resolvedTarget.child,
                currentRef = RunRef.QueueId(queueId),
            )
        // TRIGGER-05: emit canonical `#q<id>` to stderr immediately after acceptance, BEFORE any wait/poll,
        // so SIGINT/SIGTERM/tool-timeout never loses the triggered run identifier in any output mode.
        echo("Triggered ${TerminalSanitizer.sanitizeCell(watched.canonicalRunId())} (queue_id=$queueId)", err = true)
        val poller =
            RunPoller(
                ctx = ctx,
                client = client,
                profile = profile,
                onInfo = { echoStyled(it) },
                onErr = { echo(it, err = true) },
            )

        // TRIGGER-05: once Jenkins accepted the trigger (201/303), NEVER discard the queue ID on any error path.
        try {
            val handoff =
                poller.waitForQueueHandoff(
                    target = watched,
                    queueId = queueId,
                    queueTimeoutMillis = queueTimeoutMs,
                    maxDeadlineMillis = if (shouldWatch) watchDeadlineMs else null,
                )
            handlePostTrigger(
                ctx = ctx,
                profile = profile,
                targetJob = targetJob,
                resolvedTarget = resolvedTarget,
                evaluation = evaluation,
                redactedParams = redactedParams,
                queueId = queueId,
                watched = watched,
                poller = poller,
                handoff = handoff,
                shouldWatch = shouldWatch,
                watchIntervalMs = watchIntervalMs,
                watchDeadlineMs = watchDeadlineMs,
            )
        } catch (e: ProgramResult) {
            throw e
        } catch (t: Throwable) {
            handlePostTriggerFailure(
                ctx = ctx,
                profile = profile,
                targetJob = targetJob,
                resolvedTarget = resolvedTarget,
                evaluation = evaluation,
                redactedParams = redactedParams,
                queueId = queueId,
                watched = watched,
                error = t,
            )
        }
    }

    private fun handleAcceptedTriggerLocationError(
        ctx: CliContext,
        profile: ResolvedProfileConfig,
        targetJob: ResolvedJobTarget,
        resolvedTarget: ResolvedTriggerTarget,
        evaluation: TriggerEvaluationResult,
        redactedParams: Map<String, String>,
        error: TriggerAcceptedLocationException,
    ): Nothing {
        val detail = error.message
        val safeDetail = TerminalSanitizer.sanitizeCell(detail)
        val extractedId = error.extractedQueueId
        val runId = extractedId?.let { RunId(null, targetJob.displayName, resolvedTarget.child, RunRef.QueueId(it)).canonical() }
        val idHint = runId?.let { " (${TerminalSanitizer.sanitizeCell(it)}, queue_id=$extractedId)" }.orEmpty()
        echo(
            "Warning: Jenkins accepted the build trigger$idHint, but its Location header was refused: $safeDetail",
            err = true,
        )
        if (ctx.global.json) {
            val payload =
                RunStartJson(
                    profile = profile.name,
                    url = profile.url,
                    job = targetJob.displayName,
                    jenkinsPath = targetJob.jenkinsPath,
                    child = resolvedTarget.child,
                    changeRequest = resolvedTarget.isChangeRequest,
                    sourceBranch = resolvedTarget.sourceBranch,
                    runId = runId,
                    queueId = extractedId,
                    status = RunStatus.QUEUED,
                    parameters = redactedParams,
                    warnings = evaluation.warnings,
                    error = detail,
                )
            echoMachine(JsonCodec.encode(RunStartJson.serializer(), payload))
        }
        throw ProgramResult(ExitCode.RUNTIME_ERROR.code)
    }

    private fun handlePostTriggerFailure(
        ctx: CliContext,
        profile: ResolvedProfileConfig,
        targetJob: ResolvedJobTarget,
        resolvedTarget: ResolvedTriggerTarget,
        evaluation: TriggerEvaluationResult,
        redactedParams: Map<String, String>,
        queueId: Long,
        watched: WatchedTarget,
        error: Throwable,
    ): Nothing {
        val runId = watched.canonicalRunId()
        val detail = error.message?.takeIf { it.isNotBlank() } ?: error::class.simpleName ?: "unexpected error"
        val exitCode = (error as? JksException)?.exitCode?.code ?: ExitCode.RUNTIME_ERROR.code
        val status = if (watched.currentRef is RunRef.BuildNumber) RunStatus.RUNNING else RunStatus.QUEUED
        echo(
            "Warning: build was already triggered (${TerminalSanitizer.sanitizeCell(runId)}, queue_id=$queueId) " +
                "before post-trigger error: ${TerminalSanitizer.sanitizeCell(detail)}",
            err = true,
        )
        renderStartOutcome(
            ctx = ctx,
            payload =
                RunStartJson(
                    profile = profile.name,
                    url = profile.url,
                    job = targetJob.displayName,
                    jenkinsPath = targetJob.jenkinsPath,
                    child = resolvedTarget.child,
                    changeRequest = resolvedTarget.isChangeRequest,
                    sourceBranch = resolvedTarget.sourceBranch,
                    runId = runId,
                    queueId = queueId,
                    number = (watched.currentRef as? RunRef.BuildNumber)?.number,
                    status = status,
                    parameters = redactedParams,
                    warnings = evaluation.warnings,
                    error = detail,
                ),
        )
        throw ProgramResult(exitCode)
    }

    /**
     * Resolves the canonical Jenkins job path, configured job entry, and canonical branch/child name
     * directly from Jenkins' `getJobDetails` response (`TRIGGER-04`, `TRIGGER-06`, `TRIGGER-07`):
     * - Prevents case-variant bypasses (`mb:MAIN` resolves to canonical `main`).
     * - Prevents alternate path shapes (`-j Platform/CI-Service-A/main`, `-j Platform/Test -b Service-A-E2E`,
     *   `-j platform/service-a-e2e`) from evading `triggerable: false` or branch/param guards.
     */
    private suspend fun resolveCanonicalTriggerTarget(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        initialJob: ResolvedJobTarget,
        explicitBranch: String?,
        gitContext: GitContext?,
    ): ResolvedTriggerTarget {
        val parentDetails = client.getJobDetails(initialJob.jenkinsPath)
        val canonicalParentPath = parentDetails.fullName.trim('/')

        if (!parentDetails.isMultibranch && explicitBranch == null) {
            return resolveStandaloneOrDirectChild(profile, parentDetails, canonicalParentPath)
        }

        val requestedBranch =
            ContextResolver.resolveBranch(
                explicitBranch = explicitBranch,
                gitContext = gitContext,
                useUpstream = upstream,
            )

        val selection = selectMultibranchChild(parentDetails, requestedBranch)
        val childDetails = client.getJobDetails(canonicalParentPath, child = selection.child)
        val canonicalChildFullPath = childDetails.fullName.trim('/')
        // TRIGGER-07: a multibranch project or folder container can never be a direct trigger target.
        requireBuildableJob(childDetails, canonicalChildFullPath)

        // TRIGGER-06 / TRIGGER-07: if `<parent> -b <child>` resolves to a standalone configured job
        // (not a multibranch branch child), rebind to that configured job so `triggerable: false` and job guards apply.
        val matchedFullJob = profile.findJobByAliasOrPath(canonicalChildFullPath)
        val isBranchChild = childDetails.hasBranchProperty || childDetails.changeRequest != null || parentDetails.isMultibranch
        if (matchedFullJob != null && !isBranchChild) {
            return ResolvedTriggerTarget(
                canonicalJob = ResolvedJobTarget(jenkinsPath = canonicalChildFullPath, configuredJob = matchedFullJob),
                child = null,
                isChangeRequest = false,
                sourceBranch = null,
                sourceBranchKnown = true,
                parameterDefinitions = childDetails.parameterDefinitions,
            )
        }
        // TRIGGER-07: if a specific branch child is explicitly marked triggerable:false, never let a triggerable parent shadow it.
        if (matchedFullJob != null && !matchedFullJob.triggerable) {
            TriggerSafetyEvaluator.enforceTriggerability(profile, matchedFullJob, canonicalChildFullPath)
        }

        val canonicalParentCfg = profile.findJobByAliasOrPath(canonicalParentPath) ?: initialJob.configuredJob ?: matchedFullJob
        val canonicalJob = ResolvedJobTarget(jenkinsPath = canonicalParentPath, configuredJob = canonicalParentCfg)

        // TRIGGER-06: always use Jenkins' canonical child name (from childDetails.name/fullName), never the typed string.
        val canonicalChild =
            childDetails.name.takeIf { it.isNotBlank() }?.let { PercentCodec.decodePreservingPlus(it) }
                ?: canonicalChildFullPath.substringAfterLast('/').takeIf { it.isNotBlank() }?.let { PercentCodec.decodePreservingPlus(it) }
                ?: selection.child

        val cr = childDetails.changeRequest ?: selection.changeRequest
        val isCr = selection.isChangeRequest || cr != null
        val sourceBranch = if (isCr) cr?.sourceBranch else canonicalChild
        return ResolvedTriggerTarget(
            canonicalJob = canonicalJob,
            child = canonicalChild,
            isChangeRequest = isCr,
            sourceBranch = sourceBranch,
            sourceBranchKnown = !isCr || sourceBranch != null,
            parameterDefinitions = childDetails.parameterDefinitions,
        )
    }

    private fun resolveStandaloneOrDirectChild(
        profile: ResolvedProfileConfig,
        details: JobInspection,
        canonicalFullPath: String,
    ): ResolvedTriggerTarget {
        // TRIGGER-07: refuse triggering a multibranch project or folder container before any POST.
        requireBuildableJob(details, canonicalFullPath)

        // TRIGGER-06 / TRIGGER-07: a branch job is ALWAYS evaluated as `<parent>:<branch>`, whether listed in `jobs:` or not.
        val parentMatch = profile.findParentJobForChildPath(canonicalFullPath)
        val isBranchJob = details.hasBranchProperty || details.changeRequest != null
        if (isBranchJob && '/' in canonicalFullPath) {
            return resolveBranchChildTarget(profile, details, canonicalFullPath, parentMatch)
        }
        if (parentMatch != null && profile.findJobByAliasOrPath(canonicalFullPath) == null) {
            return resolveBranchChildTarget(profile, details, canonicalFullPath, parentMatch)
        }

        val matchedJob = profile.findJobByAliasOrPath(canonicalFullPath)
        val canonicalJob = ResolvedJobTarget(jenkinsPath = canonicalFullPath, configuredJob = matchedJob)
        return ResolvedTriggerTarget(
            canonicalJob = canonicalJob,
            child = null,
            isChangeRequest = false,
            sourceBranch = null,
            sourceBranchKnown = true,
            parameterDefinitions = details.parameterDefinitions,
        )
    }

    private fun resolveBranchChildTarget(
        profile: ResolvedProfileConfig,
        details: JobInspection,
        canonicalFullPath: String,
        parentMatch: Pair<io.jkscli.core.config.ResolvedJobConfig, String>?,
    ): ResolvedTriggerTarget {
        val canonicalParentPath = canonicalFullPath.substringBeforeLast('/')
        val rawChildSegment = parentMatch?.second ?: canonicalFullPath.substringAfterLast('/')
        val directCfg = profile.findJobByAliasOrPath(canonicalFullPath)
        if (directCfg != null && !directCfg.triggerable) {
            TriggerSafetyEvaluator.enforceTriggerability(profile, directCfg, canonicalFullPath)
        }
        val configuredJob =
            parentMatch?.first
                ?: profile.findJobByAliasOrPath(canonicalParentPath)
                ?: directCfg
        val canonicalChild =
            details.name.takeIf { it.isNotBlank() }?.let { PercentCodec.decodePreservingPlus(it) }
                ?: PercentCodec.decodePreservingPlus(rawChildSegment)
        val cr = details.changeRequest
        val isCr = cr != null
        val sourceBranch = if (cr != null) cr.sourceBranch else canonicalChild
        return ResolvedTriggerTarget(
            canonicalJob = ResolvedJobTarget(jenkinsPath = canonicalParentPath, configuredJob = configuredJob),
            child = canonicalChild,
            isChangeRequest = isCr,
            sourceBranch = sourceBranch,
            sourceBranchKnown = !isCr || sourceBranch != null,
            parameterDefinitions = details.parameterDefinitions,
        )
    }

    private fun requireBuildableJob(
        details: JobInspection,
        canonicalPath: String,
    ) {
        if (details.isMultibranch || details.isFolder) {
            throw UsageException(
                "Target '$canonicalPath' is a multibranch project or folder, not a buildable job — " +
                    "specify a branch or child job with <job>:<branch> or -b <branch>.",
            )
        }
    }

    private data class ChildSelection(
        val child: String,
        val isChangeRequest: Boolean,
        val changeRequest: ChangeRequestInfo?,
    )

    private fun selectMultibranchChild(
        parentDetails: JobInspection,
        requestedBranch: String,
    ): ChildSelection {
        val directChild =
            parentDetails.children.firstOrNull { it.decodedName.equals(requestedBranch, ignoreCase = true) }
        if (directChild?.changeRequest != null) {
            return ChildSelection(directChild.decodedName, true, directChild.changeRequest)
        }
        // TRIGGER-04: default to active same-repo MR/PR job for this branch unless `--branch-job` is passed.
        if (!branchJob) {
            val crChild = RunDiscovery.findChangeRequestForBranch(parentDetails.children, requestedBranch)
            if (crChild != null) {
                return ChildSelection(crChild.decodedName, true, crChild.changeRequest)
            }
        }
        return ChildSelection(directChild?.decodedName ?: requestedBranch, false, null)
    }

    private fun confirmProtectedTrigger(
        ctx: CliContext,
        targetJob: ResolvedJobTarget,
        resolvedTarget: ResolvedTriggerTarget,
        evaluation: TriggerEvaluationResult,
    ) {
        val label =
            if (resolvedTarget.child != null) {
                "${targetJob.displayName}:${resolvedTarget.child}"
            } else {
                targetJob.displayName
            }
        val safeLabel = TerminalSanitizer.sanitizeCell(label)
        val safeReasons = TerminalSanitizer.sanitizeCell(evaluation.protectedViolations.joinToString("; "))
        val answer =
            ctx.deps.lineReader("Protected trigger '$safeLabel' ($safeReasons). Proceed? [y/N]: ")
                ?.trim()
                ?.lowercase()
        if (answer != "y" && answer != "yes") {
            throw SafetyException("Protected build trigger cancelled by user.")
        }
    }

    private suspend fun handlePostTrigger(
        ctx: CliContext,
        profile: ResolvedProfileConfig,
        targetJob: ResolvedJobTarget,
        resolvedTarget: ResolvedTriggerTarget,
        evaluation: TriggerEvaluationResult,
        redactedParams: Map<String, String>,
        queueId: Long,
        watched: WatchedTarget,
        poller: RunPoller,
        handoff: QueueHandoffResult,
        shouldWatch: Boolean,
        watchIntervalMs: Long,
        watchDeadlineMs: Long?,
    ) {
        if (handoff is QueueHandoffResult.Cancelled) {
            val cancelledId = RunId(null, targetJob.displayName, resolvedTarget.child, RunRef.QueueId(queueId)).canonical()
            renderStartOutcome(
                ctx = ctx,
                payload =
                    buildStartPayload(
                        profile = profile,
                        targetJob = targetJob,
                        resolvedTarget = resolvedTarget,
                        evaluation = evaluation,
                        redactedParams = redactedParams,
                        runId = cancelledId,
                        queueId = queueId,
                        status = RunStatus.ABORTED,
                    ),
            )
            throw ProgramResult(ExitCode.QUEUE_CANCELLED.code)
        }

        val assignedNum = (handoff as? QueueHandoffResult.Assigned)?.buildNumber
        val runId = watched.canonicalRunId()
        val initialStatus = if (assignedNum != null) RunStatus.RUNNING else RunStatus.QUEUED

        if (!shouldWatch) {
            renderStartOutcome(
                ctx = ctx,
                payload =
                    buildStartPayload(
                        profile = profile,
                        targetJob = targetJob,
                        resolvedTarget = resolvedTarget,
                        evaluation = evaluation,
                        redactedParams = redactedParams,
                        runId = runId,
                        queueId = queueId,
                        number = assignedNum,
                        status = initialStatus,
                    ),
            )
            return
        }

        if (!ctx.global.json && !ctx.global.quiet) {
            echo("Watching ${TerminalSanitizer.sanitizeCell(runId)} (${initialStatus.wireName})...", err = true)
        }
        val watchOutcome =
            poller.pollTargetsSharedLoop(
                targets = listOf(watched),
                intervalMs = watchIntervalMs,
                deadlineMs = watchDeadlineMs,
                saveRoot = saveDir?.let { Path.of(it) },
                multiRunLayout = false,
                streamHumanEntries = !ctx.global.json,
            )
        val entry = watchOutcome.results.firstOrNull()
        if (ctx.global.json) {
            val payload =
                buildStartPayload(
                    profile = profile,
                    targetJob = targetJob,
                    resolvedTarget = resolvedTarget,
                    evaluation = evaluation,
                    redactedParams = redactedParams,
                    runId = entry?.runId ?: runId,
                    queueId = queueId,
                    number = (watched.currentRef as? RunRef.BuildNumber)?.number ?: assignedNum,
                    status = entry?.status ?: initialStatus,
                    watchResult = entry,
                )
            echoMachine(JsonCodec.encode(RunStartJson.serializer(), payload))
        }
        if (watchOutcome.exitCode != ExitCode.SUCCESS.code) {
            throw ProgramResult(watchOutcome.exitCode)
        }
    }

    private fun buildStartPayload(
        profile: ResolvedProfileConfig,
        targetJob: ResolvedJobTarget,
        resolvedTarget: ResolvedTriggerTarget,
        evaluation: TriggerEvaluationResult,
        redactedParams: Map<String, String>,
        runId: String,
        queueId: Long,
        number: Int? = null,
        status: RunStatus,
        watchResult: WatchResultEntryJson? = null,
    ): RunStartJson =
        RunStartJson(
            profile = profile.name,
            url = profile.url,
            job = targetJob.displayName,
            jenkinsPath = targetJob.jenkinsPath,
            child = resolvedTarget.child,
            changeRequest = resolvedTarget.isChangeRequest,
            sourceBranch = resolvedTarget.sourceBranch,
            runId = runId,
            queueId = queueId,
            number = number,
            status = status,
            parameters = redactedParams,
            warnings = evaluation.warnings,
            watchResult = watchResult,
        )

    private fun renderDryRun(
        ctx: CliContext,
        profile: ResolvedProfileConfig,
        targetJob: ResolvedJobTarget,
        resolvedTarget: ResolvedTriggerTarget,
        evaluation: TriggerEvaluationResult,
        redactedParams: Map<String, String>,
    ) {
        val payload =
            RunStartJson(
                profile = profile.name,
                url = profile.url,
                job = targetJob.displayName,
                jenkinsPath = targetJob.jenkinsPath,
                child = resolvedTarget.child,
                changeRequest = resolvedTarget.isChangeRequest,
                sourceBranch = resolvedTarget.sourceBranch,
                dryRun = true,
                parameters = redactedParams,
                warnings = evaluation.warnings,
            )
        when {
            ctx.global.json -> echoMachine(JsonCodec.encode(RunStartJson.serializer(), payload))
            ctx.global.quiet -> {
                val targetLabel = if (resolvedTarget.child != null) "${targetJob.displayName}:${resolvedTarget.child}" else targetJob.displayName
                echoMachine(targetLabel)
            }
            else -> renderDryRunHuman(profile, targetJob, resolvedTarget, evaluation, redactedParams)
        }
    }

    private fun renderDryRunHuman(
        profile: ResolvedProfileConfig,
        targetJob: ResolvedJobTarget,
        resolvedTarget: ResolvedTriggerTarget,
        evaluation: TriggerEvaluationResult,
        redactedParams: Map<String, String>,
    ) {
        val clean = TerminalSanitizer::sanitizeCell
        val targetLabel = if (resolvedTarget.child != null) "${targetJob.displayName}:${resolvedTarget.child}" else targetJob.displayName
        echo("Dry run (no build triggered):")
        echo("  Profile: ${clean(profile.name)}")
        echo("  URL:     ${clean(profile.url)}")
        echo("  Target:  ${clean(targetLabel)} (${clean(targetJob.jenkinsPath)})")
        if (resolvedTarget.isChangeRequest) {
            echo("  MR/PR:   yes (source branch: ${clean(resolvedTarget.sourceBranch ?: "unknown")})")
        }
        if (redactedParams.isEmpty()) {
            echo("  Params:  (none)")
        } else {
            echo("  Params:")
            redactedParams.forEach { (k, v) -> echo("    ${clean(k)}=${clean(v)}") }
        }
        if (evaluation.requiresTtyConfirmation) {
            echo("  Note:    live trigger will prompt for interactive TTY confirmation.")
        }
    }

    private fun renderStartOutcome(
        ctx: CliContext,
        payload: RunStartJson,
    ) {
        val runId = payload.runId.orEmpty()
        when {
            ctx.global.json -> echoMachine(JsonCodec.encode(RunStartJson.serializer(), payload))
            ctx.global.quiet -> echoMachine(runId)
            else -> echo("${TerminalSanitizer.sanitizeCell(runId)}  ${payload.status?.wireName ?: "queued"}")
        }
    }
}

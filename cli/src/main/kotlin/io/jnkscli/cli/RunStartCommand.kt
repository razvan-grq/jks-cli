package io.jnkscli.cli

import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import io.jnkscli.core.config.AliasExpander
import io.jnkscli.core.config.ContextResolver
import io.jnkscli.core.config.TriggerSafetyEvaluator
import io.jnkscli.core.model.ExitCode
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.requireNotNullUsage
import io.jnkscli.core.model.requireSafety
import io.jnkscli.core.model.requireUsage
import io.jnkscli.jenkins.RunArchiver
import kotlinx.coroutines.runBlocking
import java.nio.file.Path

/**
 * Triggers a Jenkins build with canonical Jenkins identity resolution, alias expansion,
 * live parameter schema validation, MR/PR default targeting, safety guards, `--dry-run`,
 * queue-to-build handoff (supporting `201` & `303`), and optional `--watch`/`--save`
 * (`TRIGGER-02`..`TRIGGER-07`).
 */
@Spec("TRIGGER-02", "TRIGGER-03", "TRIGGER-04", "TRIGGER-05", "TRIGGER-06", "TRIGGER-07", "CLI-06")
class RunStartCommand : JnksSubcommand(name = "start") {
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
        val watchOptions = parseWatchOptions(ctx)
        val explicitParams = AliasExpander.parseParamSpecs(paramFlags)
        val parsedTarget = ContextResolver.parseTargetOrFlags(targetArg, jobFlag, branchFlag)
        requireUsage(parsedTarget?.profile == null || ctx.global.profile == null || parsedTarget.profile == ctx.global.profile) {
            "Conflicting profiles: target specifies '${parsedTarget?.profile}@' but -P/--profile specifies '${ctx.global.profile}'"
        }

        val profile = ctx.resolveProfile(explicitOverride = parsedTarget?.profile)
        val gitContext = ctx.gitContext()
        if (!upstream && parsedTarget?.child == null) {
            ctx.emitUpstreamWarningIfNeeded(this)
        }
        val initialJob =
            requireNotNullUsage(ContextResolver.resolveJob(profile, explicitJob = parsedTarget?.job, gitContext = gitContext)) {
                "No target job resolved. Pass a target, -j/--job, or run inside a git repo matching 'repo_match'."
            }

        // TRIGGER-07: fast-fail allowlist / triggerable:false BEFORE any Jenkins HTTP call.
        TriggerSafetyEvaluator.enforceTriggerability(profile, initialJob.configuredJob, initialJob.jenkinsPath)
        // IO-04: validate `--save` target BEFORE any trigger POST (exit 10 on symlink, non-dir, or non-empty dir).
        watchOptions.saveDir?.let { RunArchiver.checkSaveTarget(it, expectedRunId = null) }

        val targetOptions =
            TriggerTargetResolutionOptions(
                explicitBranch = parsedTarget?.child,
                gitContext = gitContext,
                useUpstream = upstream,
                branchJob = branchJob,
            )

        val outcome =
            executeWithClient(ctx, profile, initialJob, targetOptions, explicitParams, watchOptions)
        val sinks =
            TriggerRenderSinks(
                echoOut = { echo(it) },
                echoMachine = { echoMachine(it) },
                echoErr = { echo(it, err = true) },
            )
        val exitCode = TriggerOutcomeRenderer.renderAndResolveExitCode(ctx, outcome, sinks)
        if (exitCode != ExitCode.SUCCESS.code) {
            throw ProgramResult(exitCode)
        }
    }

    private fun executeWithClient(
        ctx: CliContext,
        profile: io.jnkscli.core.config.ResolvedProfileConfig,
        initialJob: io.jnkscli.core.config.ResolvedJobTarget,
        targetOptions: TriggerTargetResolutionOptions,
        explicitParams: List<Pair<String, String>>,
        watchOptions: TriggerWatchOptions,
    ): TriggerOutcome =
        ctx.openClient(profile).use { client ->
            runBlocking {
                val resolvedTarget = TriggerTargetResolver.resolve(client, profile, initialJob, targetOptions)
                val plan =
                    TriggerCoordinator.buildPlan(
                        ctx = ctx,
                        profile = profile,
                        target = resolvedTarget,
                        aliasFlags = aliasFlags,
                        explicitParams = explicitParams,
                        allowProtected = allowProtected,
                    )
                plan.evaluation.warnings.forEach { echo(it, err = true) }
                if (dryRun) {
                    TriggerOutcome.DryRun(plan)
                } else {
                    if (plan.evaluation.requiresTtyConfirmation) {
                        confirmProtectedTrigger(ctx, plan)
                    }
                    TriggerCoordinator.dispatchAndAwait(
                        ctx = ctx,
                        client = client,
                        plan = plan,
                        watchOptions = watchOptions,
                        onInfo = { echoStyled(it) },
                        onErr = { echo(it, err = true) },
                    )
                }
            }
        }

    private fun parseWatchOptions(ctx: CliContext): TriggerWatchOptions {
        val queueTimeoutMs = DurationParser.parseNonNegativeMillis(queueTimeoutRaw)
        val intervalMs = DurationParser.parseMillis(intervalRaw)
        requireUsage(intervalMs >= ctx.deps.minPollIntervalMillis) {
            "Poll interval '$intervalRaw' is below the safe minimum of ${DurationParser.formatMillis(ctx.deps.minPollIntervalMillis)} (API-03)"
        }
        val deadlineMs =
            timeoutRaw?.let {
                DurationParser.computeDeadlineMillis(ctx.deps.nowMillis(), DurationParser.parseMillis(it))
            }
        val savePath = saveDir?.let { Path.of(it) }
        return TriggerWatchOptions(
            queueTimeoutMs = queueTimeoutMs,
            shouldWatch = watch || savePath != null,
            intervalMs = intervalMs,
            deadlineMs = deadlineMs,
            saveDir = savePath,
        )
    }

    private fun confirmProtectedTrigger(
        ctx: CliContext,
        plan: TriggerPlan,
    ) {
        // TRIGGER-06: require interactive stdin console; never accept piped input via readlnOrNull().
        requireSafety(ctx.deps.isStdinTty()) {
            "Protected build trigger requires an interactive terminal for confirmation."
        }
        val safeLabel = TerminalSanitizer.sanitizeCell(plan.target.targetLabel())
        val safeReasons = TerminalSanitizer.sanitizeCell(plan.evaluation.protectedViolations.joinToString("; "))
        val answer =
            ctx.deps.lineReader("Protected trigger '$safeLabel' ($safeReasons). Proceed? [y/N]: ")
                ?.trim()
                ?.lowercase()
        requireSafety(answer == "y" || answer == "yes") {
            "Protected build trigger cancelled by user."
        }
    }
}

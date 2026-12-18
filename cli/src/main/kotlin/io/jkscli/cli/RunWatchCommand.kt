package io.jkscli.cli

import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import io.jkscli.core.config.ContextResolver
import io.jkscli.core.io.JsonCodec
import io.jkscli.core.model.ExitCode
import io.jkscli.core.model.RunId
import io.jkscli.core.model.RunRef
import io.jkscli.core.model.Slugger
import io.jkscli.core.model.Spec
import io.jkscli.core.model.UsageException
import io.jkscli.jenkins.RunArchiver
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * Watches a single run (`jks run watch <run>`) or all currently active runs in `--mine`
 * (`jks run watch`) using [RunPoller] (`COMMANDS-06`, `COMMANDS-07`, `IO-04`).
 */
@Spec("COMMANDS-06", "COMMANDS-07", "COMMANDS-03", "IO-04", "API-03")
class RunWatchCommand : JksSubcommand(name = "watch") {
    private val runArg by argument(name = "run", help = "$RUN_ID_ARG_HELP (omit to watch all active runs in --mine)").optional()
    private val saveDir by option("--save", help = "Save completed run(s) to this directory")
    private val intervalRaw by option("--interval", help = "Poll interval (default 20s)").default("20s")
    private val timeoutRaw by option("--timeout", help = "Maximum watch duration (default: none)")

    override fun run() {
        val ctx = effectiveContext()
        val intervalMs = validateInterval(ctx)
        val deadlineMs =
            timeoutRaw?.let {
                DurationParser.computeDeadlineMillis(ctx.deps.nowMillis(), DurationParser.parseMillis(it))
            }

        val watchOutcome =
            if (runArg != null) {
                watchSingleRun(ctx, runArg!!, intervalMs, deadlineMs)
            } else {
                watchAllMine(ctx, intervalMs, deadlineMs)
            }

        renderOutcome(ctx, watchOutcome)
        if (watchOutcome.exitCode != ExitCode.SUCCESS.code) {
            throw ProgramResult(watchOutcome.exitCode)
        }
    }

    private fun validateInterval(ctx: CliContext): Long {
        val intervalMs = DurationParser.parseMillis(intervalRaw)
        if (intervalMs < ctx.deps.minPollIntervalMillis) {
            throw UsageException(
                "Poll interval '$intervalRaw' is below the safe minimum of ${DurationParser.formatMillis(ctx.deps.minPollIntervalMillis)} (API-03)",
            )
        }
        return intervalMs
    }

    private fun watchSingleRun(
        ctx: CliContext,
        rawRunId: String,
        intervalMs: Long,
        deadlineMs: Long?,
    ): RunWatchJson {
        val input = ctx.resolveRunInput(rawRunId)
        // IO-04: validate single-run `--save` target before polling starts (exit 10 on unusable/foreign target).
        saveDir?.let { rawDir ->
            val expectedRunId =
                if (input.runId.ref is RunRef.BuildNumber) {
                    RunId(null, input.jobDisplayName, input.runId.child, input.runId.ref).canonical()
                } else {
                    null
                }
            RunArchiver.checkSaveTarget(Path.of(rawDir), expectedRunId = expectedRunId)
        }
        val target =
            WatchedTarget(
                jenkinsJobPath = input.jenkinsJobPath,
                jobDisplayName = input.jobDisplayName,
                child = input.runId.child,
                currentRef = input.runId.ref,
            )

        return ctx.openClient(input.profile).use { client ->
            runBlocking {
                RunPoller(
                    ctx = ctx,
                    client = client,
                    profile = input.profile,
                    onInfo = { echoStyled(it) },
                    onErr = { echo(it, err = true) },
                ).pollTargetsSharedLoop(
                    targets = listOf(target),
                    intervalMs = intervalMs,
                    deadlineMs = deadlineMs,
                    saveRoot = saveDir?.let { Path.of(it) },
                    multiRunLayout = false,
                )
            }
        }
    }

    private fun watchAllMine(
        ctx: CliContext,
        intervalMs: Long,
        deadlineMs: Long?,
    ): RunWatchJson {
        val profile = ctx.resolveProfile()
        // IO-04: validate multi-run `--save` root before polling starts (refuse symlinks or non-directory paths).
        saveDir?.let { validateMultiRunSaveRoot(Path.of(it)) }
        val gitContext = ctx.gitContext()
        ctx.emitUpstreamWarningIfNeeded(this)
        val inferredJob = ContextResolver.resolveJob(profile, gitContext = gitContext)

        return ctx.openClient(profile).use { client ->
            runBlocking {
                val snapshot = RunDiscovery.collectAllConfiguredSnapshot(client, profile, onWarning = ctx::warn)
                val mineActive =
                    RunDiscovery.filterMine(
                        allRuns = snapshot.runs,
                        profile = profile,
                        targetJobDisplayName = inferredJob?.displayName,
                        targetBranch = gitContext?.localBranch,
                        changeRequestChildrenByJobAndBranch = snapshot.changeRequestChildrenByJobAndBranch,
                    ).filter { it.status.isActive }

                if (mineActive.isEmpty()) {
                    return@runBlocking RunWatchJson(
                        profile = profile.name,
                        exitCode = ExitCode.NOTHING_TO_WATCH.code,
                        results = emptyList(),
                    )
                }

                val targets =
                    mineActive.map { active ->
                        val parsed = RunId.parse(active.runId)
                        val fullJobPath = profile.findJobByAliasOrPath(parsed.job)?.path ?: parsed.job
                        WatchedTarget(
                            jenkinsJobPath = fullJobPath,
                            jobDisplayName = parsed.job,
                            child = parsed.child,
                            currentRef = parsed.ref,
                        )
                    }
                saveDir?.let { rawRoot ->
                    val root = Path.of(rawRoot)
                    for (t in targets) {
                        val ref = t.currentRef
                        if (ref is RunRef.BuildNumber) {
                            val dest = root.resolve(Slugger.runDirectoryName(t.jobDisplayName, t.child, ref.number))
                            RunArchiver.checkSaveTarget(dest, expectedRunId = t.canonicalRunId())
                        }
                    }
                }

                RunPoller(
                    ctx = ctx,
                    client = client,
                    profile = profile,
                    onInfo = { echoStyled(it) },
                    onErr = { echo(it, err = true) },
                ).pollTargetsSharedLoop(
                    targets = targets,
                    intervalMs = intervalMs,
                    deadlineMs = deadlineMs,
                    saveRoot = saveDir?.let { Path.of(it) },
                    multiRunLayout = true,
                )
            }
        }
    }

    private fun validateMultiRunSaveRoot(saveRoot: Path) {
        val normalized = saveRoot.toAbsolutePath().normalize()
        if (Files.isSymbolicLink(normalized)) {
            throw UsageException("Refusing to save into symlink directory '$normalized' (IO-04)")
        }
        var cursor: Path? = normalized
        while (cursor != null && !Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
            cursor = cursor.parent
        }
        if (cursor != null && !Files.isDirectory(cursor)) {
            throw UsageException("Cannot save into '$normalized': '$cursor' is not a directory (IO-04)")
        }
    }

    private fun renderOutcome(
        ctx: CliContext,
        outcome: RunWatchJson,
    ) {
        when {
            ctx.global.json -> echoMachine(JsonCodec.encode(RunWatchJson.serializer(), outcome))
            outcome.results.isEmpty() && !ctx.global.quiet -> echo("Nothing active to watch.")
            else -> Unit // Non-JSON entries were already streamed immediately as each run completed.
        }
    }
}

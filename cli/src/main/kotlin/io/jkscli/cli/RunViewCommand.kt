package io.jkscli.cli

import com.github.ajalt.clikt.parameters.arguments.argument
import io.jkscli.core.io.JsonCodec
import io.jkscli.core.model.NodeWaitAnalysis
import io.jkscli.core.model.NotFoundException
import io.jkscli.core.model.RunRef
import io.jkscli.core.model.RunStatus
import io.jkscli.core.model.Spec
import io.jkscli.core.model.TimestampWaitParser
import io.jkscli.jenkins.JenkinsClient
import kotlinx.coroutines.runBlocking

@Spec("COMMANDS-04", "COMMANDS-03", "COMMANDS-05", "COMMANDS-07", "CLI-06")
class RunViewCommand : JksSubcommand(name = "view") {
    private val runArg by argument(name = "run", help = "$RUN_ID_ARG_HELP (e.g. service-a:main#14 or service-a#q7)")

    override fun run() {
        val ctx = effectiveContext()
        val input = ctx.resolveRunInput(runArg)

        val view =
            ctx.openClient(input.profile).use { client ->
                runBlocking {
                    when (val ref = input.runId.ref) {
                        is RunRef.QueueId -> fetchQueueView(client, input, ref.id)
                        is RunRef.BuildNumber -> fetchBuildView(ctx, client, input, ref.number)
                    }
                }
            }

        renderView(ctx, view)
    }

    private suspend fun fetchQueueView(
        client: JenkinsClient,
        input: ResolvedRunInput,
        queueId: Long,
    ): RunViewJson {
        val item = client.getQueueItem(queueId)
        RunDiscovery.verifyQueueItemMatchesJob(
            item = item,
            jenkinsJobPath = input.jenkinsJobPath,
            child = input.runId.child,
            baseUrl = client.config.normalizedBaseUrl,
        )
        val status =
            when {
                item.cancelled -> RunStatus.ABORTED
                item.executableNumber != null -> RunStatus.RUNNING
                else -> RunStatus.QUEUED
            }
        return RunViewJson(
            profile = input.profile.name,
            runId = input.runId.withoutProfile().canonical(),
            status = status,
            url = item.executableUrl ?: item.jobUrl,
            timestampMillis = item.inQueueSinceMillis,
            causes = item.causes,
            queueItem = item,
        )
    }

    private suspend fun fetchBuildView(
        ctx: CliContext,
        client: JenkinsClient,
        input: ResolvedRunInput,
        buildNumber: Int,
    ): RunViewJson {
        val details =
            client.getRun(
                jenkinsJobPath = input.jenkinsJobPath,
                child = input.runId.child,
                buildNumber = buildNumber,
                profileName = input.profile.name,
                jobDisplayName = input.jobDisplayName,
            )

        val wfApi = client.getWfApiDescribe(input.jenkinsJobPath, input.runId.child, buildNumber)
        if (wfApi == null && !ctx.global.quiet) {
            echo("Warning: Stage View API (wfapi) unavailable (HTTP 404); stage summary omitted.", err = true)
        }

        val waitAnalysis = resolveNodeWait(client, input, buildNumber)
        val stages =
            wfApi?.stages.orEmpty().map { st ->
                st.copy(nodeWaitMillis = waitAnalysis.stageWaitMillis[st.name])
            }
        val testReport = client.getTestReport(input.jenkinsJobPath, input.runId.child, buildNumber)?.summary
        val downstream =
            RunDiscovery.discoverDownstream(
                client = client,
                profile = input.profile,
                parentJobPath = input.jenkinsJobPath,
                parentChild = input.runId.child,
                parentNumber = buildNumber,
            ).map { it.ref }

        return RunViewJson(
            profile = input.profile.name,
            runId = details.summary.runId,
            status = details.summary.status,
            url = details.summary.url,
            timestampMillis = details.summary.timestampMillis,
            durationMillis = details.summary.durationMillis,
            totalNodeWaitMillis = waitAnalysis.totalWaitMillis,
            unscopedNodeWaitMillis = waitAnalysis.unscopedWaitMillis,
            causes = details.summary.causes,
            stages = stages,
            testReport = testReport,
            downstream = downstream,
        )
    }

    private suspend fun resolveNodeWait(
        client: JenkinsClient,
        input: ResolvedRunInput,
        buildNumber: Int,
    ): NodeWaitAnalysis {
        // COMMANDS-07: only degrade on 404; never swallow auth/forbidden/server failures.
        val consoleText =
            try {
                client.getConsoleText(input.jenkinsJobPath, input.runId.child, buildNumber)
            } catch (_: NotFoundException) {
                ""
            }
        val rawWait = TimestampWaitParser.parse(consoleText)
        if (rawWait.hasTimestamps) return rawWait

        val tsConsole = client.getTimestampedConsole(input.jenkinsJobPath, input.runId.child, buildNumber)
        return if (!tsConsole.isNullOrBlank()) TimestampWaitParser.parse(tsConsole) else rawWait
    }

    private fun renderView(
        ctx: CliContext,
        view: RunViewJson,
    ) {
        when {
            ctx.global.json -> echoMachine(JsonCodec.encode(RunViewJson.serializer(), view))
            ctx.global.quiet -> echoMachine("${view.runId} ${view.status.wireName}")
            else -> renderHumanView(view)
        }
    }

    private fun renderHumanView(view: RunViewJson) {
        val clean = TerminalSanitizer::sanitizeCell
        echo("Run:      ${clean(view.runId)} (profile: ${clean(view.profile)})")
        echo("Status:   ${view.status.wireName}")
        view.url?.let { echo("URL:      ${clean(it)}") }
        view.durationMillis?.let { echo("Duration: ${DurationParser.formatMillis(it)}") }
        view.totalNodeWaitMillis?.let { echo("NodeWait: ${DurationParser.formatMillis(it)}") }

        view.queueItem?.let { q ->
            q.why?.let { echo("QueueWhy: ${clean(it)}") }
            q.executableNumber?.let { echo("Assigned: #$it") }
            if (q.cancelled) echo("Cancelled: true")
        }

        if (view.stages.isNotEmpty()) {
            echo("Stages:")
            view.stages.forEach { st ->
                val waitText = st.nodeWaitMillis?.let { " (wait ${DurationParser.formatMillis(it)})" } ?: ""
                echo("  - ${clean(st.name)}: ${clean(st.status)} (${DurationParser.formatMillis(st.durationMillis)})$waitText")
            }
        }

        view.testReport?.let { tr ->
            echo("Tests:    ${tr.passCount} passed, ${tr.failCount} failed, ${tr.skipCount} skipped (${tr.totalCount} total)")
        }

        if (view.downstream.isNotEmpty()) {
            echo("Downstream:")
            view.downstream.forEach { ds -> echo("  - ${clean(ds.runId)}: ${ds.status.wireName}") }
        }
    }
}

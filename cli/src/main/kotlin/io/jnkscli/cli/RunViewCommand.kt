package io.jnkscli.cli

import com.github.ajalt.clikt.parameters.arguments.argument
import io.jnkscli.core.io.JsonCodec
import io.jnkscli.core.model.NodeWaitAnalysis
import io.jnkscli.core.model.RunRef
import io.jnkscli.core.model.Spec
import io.jnkscli.jenkins.JenkinsClient
import io.jnkscli.jenkins.NodeWaitLookup
import io.jnkscli.jenkins.NodeWaitResolver
import kotlinx.coroutines.runBlocking

@Spec("COMMANDS-04", "COMMANDS-03", "COMMANDS-05", "COMMANDS-07", "CLI-06")
class RunViewCommand : JnksSubcommand(name = "view") {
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
        return RunViewJson(
            profile = input.profile.name,
            runId = input.runId.withoutProfile().canonical(),
            status = item.toRunStatus(),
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
        val warnings = WarningLog { echo(it, err = true) }
        val warnOmitted = if (ctx.global.quiet) warnings::record else warnings::warn
        if (wfApi == null) warnOmitted(STAGES_OMITTED_WARNING)

        val waitAnalysis =
            when (val lookup = NodeWaitResolver.resolveForRun(client, input.jenkinsJobPath, input.runId.child, buildNumber)) {
                is NodeWaitLookup.Analyzed -> lookup.analysis
                is NodeWaitLookup.LogTooLarge -> NodeWaitAnalysis.EMPTY.also { warnOmitted(waitsOmittedWarning(lookup)) }
            }
        val stages =
            wfApi?.stages.orEmpty().map { st ->
                st.copy(nodeWaitMillis = waitAnalysis.stageWaitMillis[st.name])
            }
        val testReport = client.getTestReport(input.jenkinsJobPath, input.runId.child, buildNumber)?.summary
        val downstream =
            RunDiscovery.discoverDownstream(
                client = client,
                profile = input.profile,
                parent =
                    DownstreamParent(input.jenkinsJobPath, input.runId.child, buildNumber, details.summary.timestampMillis),
                onWarning = warnings::warn,
            ).map(DiscoveredDownstream::ref)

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
            warnings = warnings.messages,
        )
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

    private fun waitsOmittedWarning(lookup: NodeWaitLookup.LogTooLarge): String {
        val size = lookup.logBytes?.let { "${it / BYTES_PER_MIB} MiB, " }.orEmpty()
        val limit = NodeWaitResolver.MAX_LOG_BYTES / BYTES_PER_MIB
        return "Warning: console log is ${size}over the $limit MiB limit; node wait times omitted."
    }

    private companion object {
        const val BYTES_PER_MIB = 1024 * 1024
        const val STAGES_OMITTED_WARNING = "Warning: Stage View API (wfapi) unavailable (HTTP 404); stage summary omitted."
    }
}

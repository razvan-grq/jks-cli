package io.jnkscli.cli

import com.github.ajalt.clikt.parameters.arguments.argument
import io.jnkscli.core.io.JsonCodec
import io.jnkscli.core.model.Spec
import kotlinx.coroutines.runBlocking

@Spec("IO-02", "CLI-06", "CLI-07")
class RunArtifactsCommand : JnksSubcommand(name = "artifacts") {
    private val runArg by argument(name = "run", help = RUN_ID_ARG_HELP)

    override fun run() {
        val ctx = effectiveContext()
        val input = ctx.resolveRunInput(runArg)
        val buildNum = requireBuildNumber(input, "Queued run '${input.runId.canonical()}' has no archived artifacts")

        val details =
            ctx.openClient(input.profile).use { client ->
                runBlocking {
                    client.getRun(
                        jenkinsJobPath = input.jenkinsJobPath,
                        child = input.runId.child,
                        buildNumber = buildNum,
                        profileName = input.profile.name,
                        jobDisplayName = input.jobDisplayName,
                    )
                }
            }

        when {
            ctx.global.json -> {
                val payload =
                    RunArtifactsJson(
                        profile = input.profile.name,
                        runId = details.summary.runId,
                        artifacts = details.artifacts,
                    )
                echoMachine(JsonCodec.encode(RunArtifactsJson.serializer(), payload))
            }

            details.artifacts.isEmpty() -> if (!ctx.global.quiet) echo("No archived artifacts.")

            ctx.global.quiet -> details.artifacts.forEach { echoMachine(it.relativePath) }

            else -> {
                val columns =
                    listOf(
                        TableColumn("PATH"),
                        TableColumn("FILE"),
                    )
                val rows =
                    details.artifacts.map { artifact ->
                        listOf(TableCell(artifact.relativePath), TableCell(artifact.fileName, CellStyle.MUTED))
                    }
                echoStyled(ctx.tableFormatter().render(columns, rows))
            }
        }
    }
}

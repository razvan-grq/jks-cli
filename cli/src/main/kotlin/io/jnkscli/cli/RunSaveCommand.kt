package io.jnkscli.cli

import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import io.jnkscli.core.io.JsonCodec
import io.jnkscli.core.io.SafePathResolver
import io.jnkscli.core.model.Spec
import io.jnkscli.jenkins.ArchiveTarget
import io.jnkscli.jenkins.RunArchiver
import kotlinx.coroutines.runBlocking
import java.nio.file.Path

@Spec("IO-04")
class RunSaveCommand : JnksSubcommand(name = "save") {
    private val runArg by argument(name = "run", help = RUN_ID_ARG_HELP)
    private val dirArg by argument(name = "dir", help = "Target archive directory")
    private val partial by option("--partial", help = "Allow archiving an in-progress run").flag()
    private val windowsSafe by option("--windows-safe", help = "Enforce Windows-safe artifact path rules on POSIX hosts").flag()

    override fun run() {
        val ctx = effectiveContext()
        val input = ctx.resolveRunInput(runArg)
        val buildNum =
            requireBuildNumber(input, "Cannot save queued run '${input.runId.canonical()}' before it has a build number")

        val archiveResult =
            ctx.openClient(input.profile).use { client ->
                runBlocking {
                    val warnings = WarningLog { echo(it, err = true) }
                    val downstream =
                        RunDiscovery.discoverDownstream(
                            client = client,
                            profile = input.profile,
                            parent = DownstreamParent(input.jenkinsJobPath, input.runId.child, buildNum),
                            onWarning = warnings::warn,
                        )
                    RunArchiver(client).save(
                        target =
                            ArchiveTarget(
                                jenkinsJobPath = input.jenkinsJobPath,
                                child = input.runId.child,
                                buildNumber = buildNum,
                                profileName = input.profile.name,
                                jobDisplayName = input.jobDisplayName,
                            ),
                        targetDir = Path.of(dirArg),
                        partial = partial,
                        downstreamTargets = downstream.map(DiscoveredDownstream::archiveTarget),
                        windowsSafe = windowsSafe || SafePathResolver.isWindowsHost(),
                        warnings = warnings.messages,
                    )
                }
            }

        ArchiveOutcomeReporter.emitArchiveWarnings(archiveResult) { echo(it, err = true) }
        renderSaveResult(ctx, input.profile.name, archiveResult)
    }

    private fun renderSaveResult(
        ctx: CliContext,
        profileName: String,
        archiveResult: io.jnkscli.jenkins.ArchiveResult,
    ) {
        when {
            ctx.global.json -> {
                val payload =
                    RunSaveJson(
                        profile = profileName,
                        runId = archiveResult.metadata.runId,
                        directory = archiveResult.directory.toString(),
                        status = archiveResult.metadata.status,
                        partial = archiveResult.metadata.partial,
                        artifactCount = archiveResult.artifactCount,
                        downstreamDirectories = archiveResult.downstreamDirectories.map(Path::toString),
                        skippedActiveDownstream = archiveResult.skippedActiveDownstream,
                        skippedArtifacts = archiveResult.skippedArtifacts,
                        warnings = archiveResult.metadata.warnings,
                    )
                echoMachine(JsonCodec.encode(RunSaveJson.serializer(), payload))
            }

            ctx.global.quiet -> echoMachine(archiveResult.directory.toString())

            else ->
                echo(
                    "Saved ${TerminalSanitizer.sanitizeCell(archiveResult.metadata.runId)} (${archiveResult.metadata.status.wireName}) " +
                        "to ${TerminalSanitizer.sanitizeCell(archiveResult.directory.toString())} " +
                        "[artifacts=${archiveResult.artifactCount}, downstream=${archiveResult.downstreamDirectories.size}].",
                )
        }
    }
}

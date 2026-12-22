package io.jnkscli.cli

import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import io.jnkscli.core.io.JsonCodec
import io.jnkscli.core.io.SafePathResolver
import io.jnkscli.core.model.ArtifactInfo
import io.jnkscli.core.model.Slugger
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.UsageException
import io.jnkscli.core.text.matchesGlob
import io.jnkscli.jenkins.JenkinsClient
import kotlinx.coroutines.runBlocking
import java.nio.file.Path
import kotlin.io.path.createDirectories

private sealed interface SingleDownloadOutcome {
    data class Downloaded(
        val file: DownloadedArtifactJson,
    ) : SingleDownloadOutcome

    data class SkippedUnsafe(
        val relativePath: String,
    ) : SingleDownloadOutcome
}

private data class DownloadOutcome(
    val runId: String,
    val files: List<DownloadedArtifactJson>,
    val skippedArtifacts: List<String>,
)

@Spec("IO-02", "IO-03")
class RunDownloadCommand : JnksSubcommand(name = "download") {
    private val runArg by argument(name = "run", help = RUN_ID_ARG_HELP)
    private val pattern by option("--pattern", help = "Glob pattern to filter artifact relative paths")
    private val outputDir by option("-o", "--output", help = "Destination directory (default: run-specific subfolder)")
    private val overwrite by option("--overwrite", help = "Overwrite existing files in destination directory").flag()
    private val windowsSafe by option("--windows-safe", help = "Enforce Windows-safe artifact path rules on POSIX hosts").flag()

    override fun run() {
        val ctx = effectiveContext()
        val input = ctx.resolveRunInput(runArg)
        val buildNum = requireBuildNumber(input, "Queued run '${input.runId.canonical()}' has no archived artifacts")

        val destRoot = resolveDestinationRoot(ctx, input, buildNum)

        val outcome =
            ctx.openClient(input.profile).use { client ->
                runBlocking { downloadMatchingArtifacts(client, input, buildNum, destRoot) }
            }

        renderDownloaded(ctx, input.profile.name, outcome)
    }

    private fun resolveDestinationRoot(
        ctx: CliContext,
        input: ResolvedRunInput,
        buildNum: Int,
    ): Path {
        val explicit = outputDir
        return if (explicit != null) {
            Path.of(explicit).toAbsolutePath().normalize()
        } else {
            ctx.deps.workingDirProvider()
                .resolve(Slugger.runDirectoryName(input.jobDisplayName, input.runId.child, buildNum))
                .toAbsolutePath()
                .normalize()
        }
    }

    private suspend fun downloadMatchingArtifacts(
        client: JenkinsClient,
        input: ResolvedRunInput,
        buildNum: Int,
        destRoot: Path,
    ): DownloadOutcome {
        val details =
            client.getRun(
                jenkinsJobPath = input.jenkinsJobPath,
                child = input.runId.child,
                buildNumber = buildNum,
                profileName = input.profile.name,
                jobDisplayName = input.jobDisplayName,
            )
        val glob = pattern
        val matching =
            if (glob != null) {
                details.artifacts.filter { it.relativePath matchesGlob glob }
            } else {
                details.artifacts
            }

        if (matching.isNotEmpty()) {
            destRoot.createDirectories()
        }
        val effectiveWindowsSafe = windowsSafe || SafePathResolver.isWindowsHost()
        val outcomes =
            matching.map { artifact ->
                downloadSingleArtifact(client, input, buildNum, destRoot, artifact, effectiveWindowsSafe)
            }
        return DownloadOutcome(
            runId = details.summary.runId,
            files = outcomes.filterIsInstance<SingleDownloadOutcome.Downloaded>().map(SingleDownloadOutcome.Downloaded::file),
            skippedArtifacts = outcomes.filterIsInstance<SingleDownloadOutcome.SkippedUnsafe>().map(SingleDownloadOutcome.SkippedUnsafe::relativePath),
        )
    }

    private suspend fun downloadSingleArtifact(
        client: JenkinsClient,
        input: ResolvedRunInput,
        buildNum: Int,
        destRoot: Path,
        artifact: ArtifactInfo,
        effectiveWindowsSafe: Boolean,
    ): SingleDownloadOutcome {
        // IO-02: skip individual unsafe artifact paths with a stderr warning while downloading all other artifacts.
        val destFile =
            try {
                SafePathResolver.resolveWithin(destRoot, artifact.relativePath, windowsSafe = effectiveWindowsSafe)
            } catch (e: UsageException) {
                val safePath = TerminalSanitizer.sanitizeCell(artifact.relativePath)
                val safeMsg = TerminalSanitizer.sanitizeCell(e.message)
                echo("Warning: skipping unsafe artifact '$safePath': $safeMsg", err = true)
                return SingleDownloadOutcome.SkippedUnsafe(artifact.relativePath)
            }
        val bytes =
            client.downloadArtifact(
                jenkinsJobPath = input.jenkinsJobPath,
                child = input.runId.child,
                buildNumber = buildNum,
                artifactRelativePath = artifact.relativePath,
                targetFile = destFile,
                replaceExisting = overwrite,
            )
        return SingleDownloadOutcome.Downloaded(
            DownloadedArtifactJson(
                relativePath = artifact.relativePath,
                savedTo = destFile.toString(),
                bytes = bytes,
            ),
        )
    }

    private fun renderDownloaded(
        ctx: CliContext,
        profileName: String,
        outcome: DownloadOutcome,
    ) {
        when {
            ctx.global.json ->
                echoMachine(
                    JsonCodec.encode(
                        RunDownloadJson.serializer(),
                        RunDownloadJson(
                            profile = profileName,
                            runId = outcome.runId,
                            files = outcome.files,
                            skippedArtifacts = outcome.skippedArtifacts,
                        ),
                    ),
                )

            ctx.global.quiet -> outcome.files.forEach { echoMachine(it.savedTo) }

            outcome.files.isEmpty() -> echo("No matching artifacts to download.")

            else ->
                outcome.files.forEach { f ->
                    echo("Downloaded ${TerminalSanitizer.sanitizeCell(f.relativePath)} -> ${TerminalSanitizer.sanitizeCell(f.savedTo)} (${f.bytes} bytes)")
                }
        }
    }
}

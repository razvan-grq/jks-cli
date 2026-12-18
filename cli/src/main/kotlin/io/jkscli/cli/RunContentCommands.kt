package io.jkscli.cli

import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import io.jkscli.core.io.AtomicFileWriter
import io.jkscli.core.io.JsonCodec
import io.jkscli.core.io.SafePathResolver
import io.jkscli.core.io.YamlCodec
import io.jkscli.core.model.BuildParameter
import io.jkscli.core.model.RunRef
import io.jkscli.core.model.Slugger
import io.jkscli.core.model.Spec
import io.jkscli.core.model.UsageException
import io.jkscli.core.text.GlobMatcher
import io.jkscli.jenkins.ArchiveTarget
import io.jkscli.jenkins.JenkinsClient
import io.jkscli.jenkins.RunArchiver
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

@Spec("IO-01")
class RunLogCommand : JksSubcommand(name = "log") {
    private val runArg by argument(name = "run", help = RUN_ID_ARG_HELP)
    private val tail by option("--tail", help = "Print only the last N lines").int()
    private val includeDownstream by option("--downstream", help = "Include console logs of linked downstream runs").flag()
    private val outputFile by option("-o", "--output", help = "Write console log atomically to file")

    override fun run() {
        val ctx = effectiveContext()
        if (tail != null && tail!! <= 0) {
            throw UsageException("--tail must be a positive integer, got $tail")
        }
        val input = ctx.resolveRunInput(runArg)
        val buildNum = requireBuildNumber(input, "Cannot fetch console log for queued run '${input.runId.canonical()}'")

        ctx.openClient(input.profile).use { client ->
            runBlocking {
                if (!includeDownstream && tail == null) {
                    streamSingleLog(ctx, client, input, buildNum)
                } else {
                    val combinedLog = fetchCombinedLog(client, input, buildNum)
                    writeOutput(ctx, combinedLog)
                }
            }
        }
    }

    private suspend fun streamSingleLog(
        ctx: CliContext,
        client: JenkinsClient,
        input: ResolvedRunInput,
        buildNum: Int,
    ) {
        val out = outputFile
        if (out != null) {
            client.streamConsoleToFile(input.jenkinsJobPath, input.runId.child, buildNum, Path.of(out))
            if (!ctx.global.quiet) {
                echo("Saved console log to $out", err = true)
            }
        } else {
            val targetStream =
                if (ctx.deps.isStdoutTty()) TtySanitizingOutputStream(ctx.deps.rawOut) else ctx.deps.rawOut
            client.streamConsoleTo(input.jenkinsJobPath, input.runId.child, buildNum, targetStream)
        }
    }

    private suspend fun fetchCombinedLog(
        client: JenkinsClient,
        input: ResolvedRunInput,
        buildNum: Int,
    ): ByteArray {
        val parentConsole = client.getConsoleBytes(input.jenkinsJobPath, input.runId.child, buildNum)
        val trimmedParent = applyTailBytes(parentConsole, tail)
        if (!includeDownstream) return trimmedParent

        val downstream =
            RunDiscovery.discoverDownstream(
                client = client,
                profile = input.profile,
                parentJobPath = input.jenkinsJobPath,
                parentChild = input.runId.child,
                parentNumber = buildNum,
            )
        val out = ByteArrayOutputStream(trimmedParent.size + 1024)
        out.writeBytes(trimmedParent)
        for (ds in downstream) {
            val dsConsole =
                client.getConsoleBytes(
                    jenkinsJobPath = ds.archiveTarget.jenkinsJobPath,
                    child = ds.archiveTarget.child,
                    buildNumber = ds.archiveTarget.buildNumber,
                )
            val currentBytes = out.toByteArray()
            if (currentBytes.isNotEmpty() && currentBytes.last() != '\n'.code.toByte()) {
                out.write('\n'.code)
            }
            out.writeBytes("\n=== Downstream: ${ds.ref.runId} ===\n".toByteArray(StandardCharsets.UTF_8))
            out.writeBytes(applyTailBytes(dsConsole, tail))
        }
        return out.toByteArray()
    }

    private fun writeOutput(
        ctx: CliContext,
        content: ByteArray,
    ) {
        val out = outputFile
        if (out != null) {
            AtomicFileWriter.writeBytes(Path.of(out), content)
            if (!ctx.global.quiet) {
                echo("Saved console log to $out", err = true)
            }
        } else {
            val targetStream =
                if (ctx.deps.isStdoutTty()) TtySanitizingOutputStream(ctx.deps.rawOut) else ctx.deps.rawOut
            targetStream.write(content)
            targetStream.flush()
        }
    }

    /**
     * Byte-exact tail preserving ANSI escapes, tabs, and non-UTF-8 bytes verbatim (`IO-01`).
     */
    private fun applyTailBytes(
        bytes: ByteArray,
        lines: Int?,
    ): ByteArray {
        if (lines == null || bytes.isEmpty()) return bytes
        val lf = '\n'.code.toByte()
        var idx = bytes.size - 1
        if (bytes[idx] == lf) {
            idx -= 1
        }
        var remaining = lines
        while (idx >= 0) {
            if (bytes[idx] == lf) {
                remaining -= 1
                if (remaining == 0) {
                    return bytes.copyOfRange(idx + 1, bytes.size)
                }
            }
            idx -= 1
        }
        return bytes
    }
}

@Spec("COMMANDS-08", "CLI-06", "CLI-07")
class RunParamsCommand : JksSubcommand(name = "params") {
    private val runArg by argument(name = "run", help = RUN_ID_ARG_HELP)
    private val diffOnly by option("--diff", help = "Show only parameters differing from job defaults").flag()
    private val yamlFormat by option("--yaml", help = "Render as a ready-to-paste aliases YAML block").flag()

    override fun run() {
        val ctx = effectiveContext()
        if (ctx.global.json && yamlFormat) {
            throw UsageException("Cannot combine --json and --yaml")
        }
        val input = ctx.resolveRunInput(runArg)

        val (params, omittedPasswords) =
            ctx.openClient(input.profile).use { client ->
                runBlocking { fetchFilteredParams(client, input) }
            }

        // COMMANDS-08: always warn on stderr to review string parameters for accidental secrets before sharing.
        echo("Note: PasswordParameterValue entries are omitted; review string parameters for secrets before sharing.", err = true)
        renderParams(ctx, input, params, omittedPasswords)
    }

    private suspend fun fetchFilteredParams(
        client: JenkinsClient,
        input: ResolvedRunInput,
    ): Pair<Map<String, String?>, List<String>> {
        val rawParams = fetchRawParams(client, input)
        val defaultsByName =
            if (diffOnly) {
                client
                    .getJobParameterDefinitions(input.jenkinsJobPath, input.runId.child)
                    .associate { it.name to it.defaultValue }
            } else {
                emptyMap()
            }
        return filterParams(rawParams, defaultsByName)
    }

    private suspend fun fetchRawParams(
        client: JenkinsClient,
        input: ResolvedRunInput,
    ): List<BuildParameter> =
        when (val ref = input.runId.ref) {
            is RunRef.BuildNumber ->
                client.getRun(
                    jenkinsJobPath = input.jenkinsJobPath,
                    child = input.runId.child,
                    buildNumber = ref.number,
                    profileName = input.profile.name,
                    jobDisplayName = input.jobDisplayName,
                ).parameters

            is RunRef.QueueId -> client.getQueueItem(ref.id).parameters
        }

    private fun filterParams(
        rawParams: List<BuildParameter>,
        defaultsByName: Map<String, String?>,
    ): Pair<Map<String, String?>, List<String>> {
        val omitted = mutableListOf<String>()
        val visible = LinkedHashMap<String, String?>()
        for (p in rawParams) {
            if (p.isPassword) {
                omitted.add(p.name)
                continue
            }
            if (diffOnly && p.name in defaultsByName && defaultsByName[p.name] == p.value) {
                continue
            }
            visible[p.name] = p.value
        }
        return visible to omitted
    }

    private fun renderParams(
        ctx: CliContext,
        input: ResolvedRunInput,
        params: Map<String, String?>,
        omittedPasswords: List<String>,
    ) {
        val canonicalId = input.runId.withoutProfile().canonical()
        when {
            ctx.global.json -> {
                val payload =
                    RunParamsJson(
                        profile = input.profile.name,
                        runId = canonicalId,
                        diff = diffOnly,
                        parameters = params,
                        omittedPasswords = omittedPasswords,
                    )
                echoMachine(JsonCodec.encode(RunParamsJson.serializer(), payload))
            }

            yamlFormat -> renderYamlAliasBlock(params)

            params.isEmpty() -> if (!ctx.global.quiet) echo("No parameters.")

            ctx.global.quiet -> params.forEach { (k, v) -> echoMachine("$k=${v ?: ""}") }

            else -> {
                val columns =
                    listOf(
                        TableColumn("PARAMETER"),
                        TableColumn("VALUE", truncatable = true),
                    )
                val rows = params.entries.map { (k, v) -> listOf(TableCell(k), TableCell(v ?: "")) }
                echoStyled(ctx.tableFormatter().render(columns, rows))
            }
        }
    }

    private fun renderYamlAliasBlock(params: Map<String, String?>) {
        // COMMANDS-08: serialize via YamlCodec so special keys/values (colons, `#`, control chars) produce valid YAML.
        val block =
            ParamsYamlAliasExport(
                aliases = mapOf("from-run" to params.mapValues { (_, v) -> v ?: "" }),
            )
        val encoded = YamlCodec.encode(ParamsYamlAliasExport.serializer(), block)
        echoMachine(encoded, trailingNewline = false)
    }
}

@Spec("IO-02", "CLI-06", "CLI-07")
class RunArtifactsCommand : JksSubcommand(name = "artifacts") {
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

@Spec("IO-02", "IO-03")
class RunDownloadCommand : JksSubcommand(name = "download") {
    private val runArg by argument(name = "run", help = RUN_ID_ARG_HELP)
    private val pattern by option("--pattern", help = "Glob pattern to filter artifact relative paths")
    private val outputDir by option("-o", "--output", help = "Destination directory (default: run-specific subfolder)")
    private val overwrite by option("--overwrite", help = "Overwrite existing files in destination directory").flag()
    private val windowsSafe by option("--windows-safe", help = "Enforce Windows-safe artifact path rules on POSIX hosts").flag()

    override fun run() {
        val ctx = effectiveContext()
        val input = ctx.resolveRunInput(runArg)
        val buildNum = requireBuildNumber(input, "Queued run '${input.runId.canonical()}' has no archived artifacts")

        val destRoot =
            if (outputDir != null) {
                Path.of(outputDir!!).toAbsolutePath().normalize()
            } else {
                ctx.deps.workingDirProvider()
                    .resolve(Slugger.runDirectoryName(input.jobDisplayName, input.runId.child, buildNum))
                    .toAbsolutePath()
                    .normalize()
            }
        Files.createDirectories(destRoot)

        val outcome =
            ctx.openClient(input.profile).use { client ->
                runBlocking { downloadMatchingArtifacts(client, input, buildNum, destRoot) }
            }

        renderDownloaded(ctx, input.profile.name, outcome)
    }

    private data class DownloadOutcome(
        val runId: String,
        val files: List<DownloadedArtifactJson>,
        val skippedArtifacts: List<String>,
    )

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
                details.artifacts.filter { GlobMatcher.matches(glob, it.relativePath) }
            } else {
                details.artifacts
            }

        val effectiveWindowsSafe = windowsSafe || SafePathResolver.isWindowsHost()
        val results = mutableListOf<DownloadedArtifactJson>()
        val skipped = mutableListOf<String>()
        for (artifact in matching) {
            // IO-02: skip individual unsafe artifact paths with a stderr warning while downloading all other artifacts.
            val destFile =
                try {
                    SafePathResolver.resolveWithin(destRoot, artifact.relativePath, windowsSafe = effectiveWindowsSafe)
                } catch (e: UsageException) {
                    val safePath = TerminalSanitizer.sanitizeCell(artifact.relativePath)
                    val safeMsg = TerminalSanitizer.sanitizeCell(e.message)
                    echo("Warning: skipping unsafe artifact '$safePath': $safeMsg", err = true)
                    skipped.add(artifact.relativePath)
                    continue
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
            results.add(
                DownloadedArtifactJson(
                    relativePath = artifact.relativePath,
                    savedTo = destFile.toString(),
                    bytes = bytes,
                ),
            )
        }
        return DownloadOutcome(runId = details.summary.runId, files = results, skippedArtifacts = skipped)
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

@Spec("IO-04")
class RunSaveCommand : JksSubcommand(name = "save") {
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
                    val downstream =
                        RunDiscovery.discoverDownstream(
                            client = client,
                            profile = input.profile,
                            parentJobPath = input.jenkinsJobPath,
                            parentChild = input.runId.child,
                            parentNumber = buildNum,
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
                        downstreamTargets = downstream.map { it.archiveTarget },
                        windowsSafe = windowsSafe || SafePathResolver.isWindowsHost(),
                    )
                }
            }

        if (archiveResult.skippedActiveDownstream.isNotEmpty()) {
            val safeSkipped = archiveResult.skippedActiveDownstream.joinToString(", ") { TerminalSanitizer.sanitizeCell(it) }
            echo("Note: skipped archiving active downstream run(s): $safeSkipped", err = true)
        }
        if (archiveResult.skippedArtifacts.isNotEmpty()) {
            val safeArtifacts = archiveResult.skippedArtifacts.joinToString("; ") { TerminalSanitizer.sanitizeCell(it) }
            echo("Warning: skipped unsafe artifact(s): $safeArtifacts", err = true)
        }

        when {
            ctx.global.json -> {
                val payload =
                    RunSaveJson(
                        profile = input.profile.name,
                        runId = archiveResult.metadata.runId,
                        directory = archiveResult.directory.toString(),
                        status = archiveResult.metadata.status,
                        partial = archiveResult.metadata.partial,
                        artifactCount = archiveResult.artifactCount,
                        downstreamDirectories = archiveResult.downstreamDirectories.map { it.toString() },
                        skippedActiveDownstream = archiveResult.skippedActiveDownstream,
                        skippedArtifacts = archiveResult.skippedArtifacts,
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

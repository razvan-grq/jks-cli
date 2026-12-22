package io.jnkscli.jenkins

import io.jnkscli.core.model.NodeWaitAnalysis
import io.jnkscli.core.model.NotFoundException
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.TimestampWaitParser
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.CodingErrorAction
import java.nio.file.Path
import kotlin.io.path.inputStream

/**
 * Shared executor/node wait analyzer (`COMMANDS-05`, `COMMANDS-07`) used by both `run view`
 * and `run save` (`ArchivePayloadBuilder`). Parses raw console text first, falling back to
 * Timestamper `/timestamps/?time=yyyy-MM-dd'T'HH:mm:ss'Z'&appendLog` only when inline
 * timestamps are absent.
 */
@Spec("COMMANDS-05", "COMMANDS-07")
object NodeWaitResolver {
    suspend fun resolveForRun(
        client: JenkinsClient,
        jenkinsJobPath: String,
        child: String?,
        buildNumber: Int,
    ): NodeWaitAnalysis {
        // COMMANDS-07: only degrade on 404; never swallow auth/forbidden/server failures.
        val consoleText =
            try {
                client.getConsoleText(jenkinsJobPath, child, buildNumber)
            } catch (_: NotFoundException) {
                ""
            }
        return resolveFromConsoleText(client, jenkinsJobPath, child, buildNumber, consoleText)
    }

    suspend fun resolveFromConsoleText(
        queries: JenkinsQueryApi,
        jenkinsJobPath: String,
        child: String?,
        buildNumber: Int,
        rawConsoleText: String,
    ): NodeWaitAnalysis {
        val rawWait = TimestampWaitParser.parse(rawConsoleText)
        return resolveFallbackIfMissingTimestamps(queries, jenkinsJobPath, child, buildNumber, rawWait)
    }

    suspend fun resolveFromConsoleFile(
        queries: JenkinsQueryApi,
        jenkinsJobPath: String,
        child: String?,
        buildNumber: Int,
        consoleFile: Path,
    ): NodeWaitAnalysis {
        // IO-01 / COMMANDS-05: stream `console.txt` line-by-line in O(1) memory while replacing
        // arbitrary non-UTF-8 bytes instead of throwing `MalformedInputException`.
        val decoder =
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE)
        val rawWait =
            BufferedReader(InputStreamReader(consoleFile.inputStream(), decoder)).use { reader ->
                TimestampWaitParser.parseLines(reader.lineSequence())
            }
        return resolveFallbackIfMissingTimestamps(queries, jenkinsJobPath, child, buildNumber, rawWait)
    }

    private suspend fun resolveFallbackIfMissingTimestamps(
        queries: JenkinsQueryApi,
        jenkinsJobPath: String,
        child: String?,
        buildNumber: Int,
        rawWait: NodeWaitAnalysis,
    ): NodeWaitAnalysis {
        if (rawWait.hasTimestamps) return rawWait
        val timestampedConsole =
            queries.getTimestampedConsole(
                jenkinsJobPath = jenkinsJobPath,
                child = child,
                buildNumber = buildNumber,
            )
        return if (!timestampedConsole.isNullOrBlank()) {
            TimestampWaitParser.parse(timestampedConsole)
        } else {
            rawWait
        }
    }
}

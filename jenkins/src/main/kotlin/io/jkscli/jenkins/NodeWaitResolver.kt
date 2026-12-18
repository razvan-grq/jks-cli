package io.jkscli.jenkins

import io.jkscli.core.model.NodeWaitAnalysis
import io.jkscli.core.model.NotFoundException
import io.jkscli.core.model.Spec
import io.jkscli.core.model.TimestampWaitParser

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

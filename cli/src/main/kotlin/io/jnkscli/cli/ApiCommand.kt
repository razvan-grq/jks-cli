package io.jnkscli.cli

import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import io.jnkscli.core.config.ResolvedJobConfig
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.UsageException
import kotlinx.coroutines.runBlocking

@Spec("API-01", "API-02", "IO-01")
class ApiCommand : JnksSubcommand(name = "api") {
    private val path by argument(name = "path", help = "Allowlisted read-only Jenkins API path")
    private val queries by option("--query", help = "Query parameter as k=v (repeatable)").multiple()

    override fun run() {
        val ctx = effectiveContext()
        val queryMap = parseQueryParams(queries)
        val profile = ctx.resolveProfile()
        val configuredJobPaths = profile.jobs.values.map(ResolvedJobConfig::path)

        ctx.openClient(profile).use { client ->
            runBlocking {
                client.streamRawApiGet(
                    rawPath = path,
                    queryParams = queryMap,
                    configuredJobPaths = configuredJobPaths,
                    allowUnrestrictedApi = profile.allowUnrestrictedApi,
                    output = ctx.deps.rawOut,
                )
            }
        }
    }

    private fun parseQueryParams(rawQueries: List<String>): Map<String, String> =
        buildMap {
            for (raw in rawQueries) {
                val (key, value) = parseSingleQueryEntry(raw)
                if (put(key, value) != null) {
                    throw UsageException("Duplicate --query key '$key': repeated keys are not supported yet")
                }
            }
        }

    private fun parseSingleQueryEntry(entry: String): Pair<String, String> {
        val eqIdx = entry.indexOf('=')
        val key = (if (eqIdx == -1) entry else entry.substring(0, eqIdx)).trim()
        val value = if (eqIdx == -1) "" else entry.substring(eqIdx + 1)
        if (key.isEmpty()) {
            throw UsageException("Invalid --query '$entry': key cannot be empty (expected k=v)")
        }
        return key to value
    }
}

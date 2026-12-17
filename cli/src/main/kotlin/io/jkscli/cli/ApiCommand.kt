package io.jkscli.cli

import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import io.jkscli.core.model.UsageException
import kotlinx.coroutines.runBlocking

class ApiCommand : JksSubcommand(name = "api") {
    private val path by argument(name = "path", help = "Allowlisted read-only Jenkins API path")
    private val queries by option("--query", help = "Query parameter as k=v (repeatable)").multiple()

    override fun run() {
        val ctx = effectiveContext()
        val profile = ctx.resolveProfile()
        val queryMap = parseQueryParams(queries)
        val configuredJobPaths = profile.jobs.values.map { it.path }

        val response =
            ctx.openClient(profile).use { client ->
                runBlocking {
                    client.rawApiGet(
                        rawPath = path,
                        queryParams = queryMap,
                        configuredJobPaths = configuredJobPaths,
                        allowUnrestrictedApi = profile.allowUnrestrictedApi,
                    )
                }
            }

        echo(response.body, trailingNewline = !response.body.endsWith('\n'))
    }

    private fun parseQueryParams(rawQueries: List<String>): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for (entry in rawQueries) {
            val eqIdx = entry.indexOf('=')
            val key = (if (eqIdx == -1) entry else entry.substring(0, eqIdx)).trim()
            val value = if (eqIdx == -1) "" else entry.substring(eqIdx + 1)
            if (key.isEmpty()) {
                throw UsageException("Invalid --query '$entry': key cannot be empty (expected k=v)")
            }
            result[key] = value
        }
        return result
    }
}

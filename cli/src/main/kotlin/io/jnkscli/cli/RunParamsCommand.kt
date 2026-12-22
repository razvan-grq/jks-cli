package io.jnkscli.cli

import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import io.jnkscli.core.io.JsonCodec
import io.jnkscli.core.io.YamlCodec
import io.jnkscli.core.model.BuildParameter
import io.jnkscli.core.model.RunRef
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.requireUsage
import io.jnkscli.jenkins.JenkinsClient
import kotlinx.coroutines.runBlocking

@Spec("COMMANDS-08", "CLI-06", "CLI-07")
class RunParamsCommand : JnksSubcommand(name = "params") {
    private val runArg by argument(name = "run", help = RUN_ID_ARG_HELP)
    private val diffOnly by option("--diff", help = "Show only parameters differing from job defaults").flag()
    private val yamlFormat by option("--yaml", help = "Render as a ready-to-paste aliases YAML block").flag()

    override fun run() {
        val ctx = effectiveContext()
        requireUsage(!(ctx.global.json && yamlFormat)) { "Cannot combine --json and --yaml" }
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

            is RunRef.QueueId -> {
                val item = client.getQueueItem(ref.id)
                RunDiscovery.verifyQueueItemMatchesJob(
                    item = item,
                    jenkinsJobPath = input.jenkinsJobPath,
                    child = input.runId.child,
                    baseUrl = client.config.normalizedBaseUrl,
                )
                item.parameters
            }
        }

    private fun filterParams(
        rawParams: List<BuildParameter>,
        defaultsByName: Map<String, String?>,
    ): Pair<Map<String, String?>, List<String>> {
        val (passwords, nonPasswords) = rawParams.partition(BuildParameter::isPassword)
        val visible =
            buildMap {
                for (p in nonPasswords) {
                    val matchesDefault = diffOnly && p.name in defaultsByName && defaultsByName[p.name] == p.value
                    if (!matchesDefault) {
                        put(p.name, p.value)
                    }
                }
            }
        return visible to passwords.map(BuildParameter::name)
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

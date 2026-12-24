package io.jnkscli.cli

import com.github.ajalt.clikt.core.NoOpCliktCommand
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.option
import io.jnkscli.core.config.AliasExpander
import io.jnkscli.core.config.ContextResolver
import io.jnkscli.core.io.JsonCodec
import io.jnkscli.core.model.Spec

class AliasCommand : NoOpCliktCommand(name = "alias") {
    init {
        subcommands(
            AliasListCommand(),
            AliasShowCommand(),
        )
    }
}

@Spec("TRIGGER-02", "CLI-06", "CLI-07")
class AliasListCommand : JnksSubcommand(name = "list") {
    private val jobFlag by option("-j", "--job", help = JOB_OPTION_HELP)

    override fun run() {
        val ctx = effectiveContext()
        val (profile, target) = ctx.selectJob(job = jobFlag)
        val resolvedJob =
            ContextResolver.resolveJob(profile, explicitJob = target?.job, gitContext = ctx.gitContext())
        if (jobFlag != null && resolvedJob?.configuredJob == null) {
            val available = profile.jobs.keys.sorted().joinToString(", ").ifEmpty { "(none)" }
            throw io.jnkscli.core.model.UsageException(
                "Job '$jobFlag' is not configured in profile '${profile.name}'. Configured jobs: $available",
            )
        }
        val configuredJob = resolvedJob?.configuredJob

        val paramAliases =
            AliasExpander.listParamAliases(profile, configuredJob).map { entry ->
                ParamAliasEntryJson(
                    job = entry.jobAlias,
                    shortName = entry.shortName,
                    targetParam = entry.targetParam,
                    source = entry.source.wireName,
                )
            }
        val bundles =
            AliasExpander.listAliases(profile, configuredJob).map { desc ->
                AliasBundleEntryJson(
                    name = desc.name,
                    scope = desc.jobAlias ?: "profile",
                    source = desc.source.wireName,
                    parameters = desc.expandedParams,
                )
            }

        when {
            ctx.global.json -> {
                val payload =
                    AliasListJson(
                        profile = profile.name,
                        job = resolvedJob?.displayName,
                        paramAliases = paramAliases,
                        aliases = bundles,
                    )
                echoMachine(JsonCodec.encode(AliasListJson.serializer(), payload))
            }

            ctx.global.quiet -> {
                bundles.forEach { echoMachine(it.name) }
                paramAliases.forEach { echoMachine(it.shortName) }
            }

            paramAliases.isEmpty() && bundles.isEmpty() ->
                echoStyled("No aliases or param_aliases configured for profile '${profile.name}'.")

            else -> renderHuman(ctx, paramAliases, bundles)
        }
    }

    private fun renderHuman(
        ctx: CliContext,
        paramAliases: List<ParamAliasEntryJson>,
        bundles: List<AliasBundleEntryJson>,
    ) {
        val formatter = ctx.tableFormatter()
        if (bundles.isNotEmpty()) {
            echoStyled("Aliases:")
            val columns =
                listOf(
                    TableColumn("ALIAS"),
                    TableColumn("SCOPE"),
                    TableColumn("SOURCE"),
                    TableColumn("PARAMETERS", truncatable = true),
                )
            val rows =
                bundles.map { b ->
                    val summary = b.parameters.entries.joinToString(", ") { (k, v) -> "$k=$v" }
                    listOf(
                        TableCell(b.name),
                        TableCell(b.scope),
                        TableCell(b.source, CellStyle.MUTED),
                        TableCell(summary),
                    )
                }
            echoStyled(formatter.render(columns, rows))
        }
        if (paramAliases.isNotEmpty()) {
            if (bundles.isNotEmpty()) echoStyled("")
            echoStyled("Param Aliases:")
            val columns =
                listOf(
                    TableColumn("SHORT"),
                    TableColumn("PARAMETER"),
                    TableColumn("JOB"),
                    TableColumn("SOURCE"),
                )
            val rows =
                paramAliases.map { p ->
                    listOf(
                        TableCell(p.shortName),
                        TableCell(p.targetParam),
                        TableCell(p.job),
                        TableCell(p.source, CellStyle.MUTED),
                    )
                }
            echoStyled(formatter.render(columns, rows))
        }
    }
}

@Spec("TRIGGER-02", "CLI-06", "CLI-07")
class AliasShowCommand : JnksSubcommand(name = "show") {
    private val aliasName by argument(name = "name", help = "Alias bundle name")
    private val jobFlag by option("-j", "--job", help = JOB_OPTION_HELP)

    override fun run() {
        val ctx = effectiveContext()
        val (profile, target) = ctx.selectJob(job = jobFlag)
        val resolvedJob =
            ContextResolver.resolveJob(profile, explicitJob = target?.job, gitContext = ctx.gitContext())
        if (jobFlag != null && resolvedJob?.configuredJob == null) {
            val available = profile.jobs.keys.sorted().joinToString(", ").ifEmpty { "(none)" }
            throw io.jnkscli.core.model.UsageException(
                "Job '$jobFlag' is not configured in profile '${profile.name}'. Configured jobs: $available",
            )
        }
        val descriptor = AliasExpander.resolveAlias(profile, resolvedJob?.configuredJob, aliasName)

        when {
            ctx.global.json -> {
                val payload =
                    AliasShowJson(
                        profile = profile.name,
                        job = resolvedJob?.displayName,
                        name = descriptor.name,
                        source = descriptor.source.wireName,
                        parameters = descriptor.expandedParams,
                    )
                echoMachine(JsonCodec.encode(AliasShowJson.serializer(), payload))
            }

            ctx.global.quiet ->
                descriptor.expandedParams.forEach { (k, v) -> echoMachine("$k=$v") }

            else -> {
                val safeName = TerminalSanitizer.sanitizeCell(descriptor.name)
                echo("Alias: $safeName (source: ${descriptor.source.wireName})")
                if (descriptor.expandedParams.isEmpty()) {
                    echo("  (no parameters)")
                } else {
                    val columns =
                        listOf(
                            TableColumn("PARAMETER"),
                            TableColumn("VALUE", truncatable = true),
                        )
                    val rows =
                        descriptor.expandedParams.entries.map { (k, v) ->
                            listOf(TableCell(k), TableCell(v))
                        }
                    echoStyled(ctx.tableFormatter().render(columns, rows))
                }
            }
        }
    }
}

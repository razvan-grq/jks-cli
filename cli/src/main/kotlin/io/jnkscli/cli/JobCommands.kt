package io.jnkscli.cli

import com.github.ajalt.clikt.core.NoOpCliktCommand
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import io.jnkscli.core.config.ContextResolver
import io.jnkscli.core.config.ResolvedJobConfig
import io.jnkscli.core.config.ResolvedJobTarget
import io.jnkscli.core.config.ResolvedProfileConfig
import io.jnkscli.core.io.JsonCodec
import io.jnkscli.core.model.GitContext
import io.jnkscli.core.model.ParameterDefinition
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.UsageException
import io.jnkscli.jenkins.JenkinsClient
import kotlinx.coroutines.runBlocking

class JobCommand : NoOpCliktCommand(name = "job") {
    init {
        subcommands(
            JobListCommand(),
            JobParamsCommand(),
        )
    }
}

@Spec("TRIGGER-01", "CLI-06", "CLI-07")
class JobListCommand : JnksSubcommand(name = "list") {
    override fun run() {
        val ctx = effectiveContext()
        val profile = ctx.resolveProfile()
        val entries =
            profile.jobs.values
                .sortedBy(ResolvedJobConfig::alias)
                .map { job ->
                    JobEntryJson(
                        alias = job.alias,
                        path = job.path,
                        repoMatch = job.repoMatch,
                        triggerable = job.triggerable,
                    )
                }

        when {
            ctx.global.json ->
                echoMachine(JsonCodec.encode(JobListJson.serializer(), JobListJson(profile = profile.name, jobs = entries)))

            ctx.global.quiet -> entries.forEach { echoMachine(it.alias) }

            entries.isEmpty() ->
                echo("No jobs configured in profile '${profile.name}'. Add entries under 'jobs:' in profiles/${profile.name}.yaml.")

            else -> {
                val columns =
                    listOf(
                        TableColumn("ALIAS"),
                        TableColumn("PATH", truncatable = true),
                        TableColumn("REPO_MATCH"),
                        TableColumn("TRIGGERABLE"),
                    )
                val rows =
                    entries.map { entry ->
                        listOf(
                            TableCell(entry.alias),
                            TableCell(entry.path),
                            TableCell(entry.repoMatch ?: "-"),
                            TableCell(
                                if (entry.triggerable) "true" else "false",
                                if (entry.triggerable) CellStyle.SUCCESS else CellStyle.MUTED,
                            ),
                        )
                    }
                echoStyled(ctx.tableFormatter().render(columns, rows))
            }
        }
    }
}

@Spec("TRIGGER-01", "CLI-06", "CLI-07")
class JobParamsCommand : JnksSubcommand(name = "params") {
    private val targetArg by argument(name = "target", help = "Target job ([profile@]job[:branch])").optional()
    private val jobFlag by option("-j", "--job", help = "Job alias or Jenkins path")
    private val branchFlag by option("-b", "--branch", help = "Branch or child job name")
    private val upstream by option("--upstream", help = "Use git upstream tracking branch (@{u})").flag()

    override fun run() {
        val ctx = effectiveContext()
        val parsedTarget = ContextResolver.parseTargetOrFlags(targetArg, jobFlag, branchFlag)
        if (parsedTarget?.profile != null && ctx.global.profile != null && parsedTarget.profile != ctx.global.profile) {
            throw UsageException(
                "Conflicting profiles: target specifies '${parsedTarget.profile}@' but -P/--profile specifies '${ctx.global.profile}'",
            )
        }
        val profile = ctx.resolveProfile(explicitOverride = parsedTarget?.profile)
        val gitContext = ctx.gitContext()
        if (!upstream && parsedTarget?.child == null) {
            ctx.emitUpstreamWarningIfNeeded(this)
        }
        val targetJob =
            ContextResolver.resolveJob(profile, explicitJob = parsedTarget?.job, gitContext = gitContext)
                ?: throw UsageException(
                    "No target job resolved. Pass a target, -j/--job, or run inside a git repo matching 'repo_match'.",
                )

        val (child, definitions) =
            ctx.openClient(profile).use { client ->
                runBlocking { fetchJobParameters(client, targetJob, parsedTarget?.child, gitContext) }
            }

        val reverseAliases = buildReverseParamAliases(targetJob)
        val entries =
            definitions.map { def ->
                JobParamEntryJson(
                    name = def.name,
                    type = def.type,
                    defaultValue = def.defaultValue,
                    choices = def.choices,
                    description = def.description,
                    isPassword = def.isPassword,
                    paramAliases = reverseAliases[def.name].orEmpty(),
                )
            }

        renderParams(ctx, profile, targetJob, child, entries)
    }

    private suspend fun fetchJobParameters(
        client: JenkinsClient,
        targetJob: ResolvedJobTarget,
        explicitBranch: String?,
        gitContext: GitContext?,
    ): Pair<String?, List<ParameterDefinition>> {
        if (explicitBranch != null) {
            return explicitBranch to client.getJobParameterDefinitions(targetJob.jenkinsPath, child = explicitBranch)
        }
        val details = client.getJobDetails(targetJob.jenkinsPath)
        if (!details.isMultibranch) {
            return null to details.parameterDefinitions
        }
        val branch =
            ContextResolver.resolveBranch(
                explicitBranch = null,
                gitContext = gitContext,
                useUpstream = upstream,
            )
        return branch to client.getJobParameterDefinitions(targetJob.jenkinsPath, child = branch)
    }

    private fun buildReverseParamAliases(targetJob: ResolvedJobTarget): Map<String, List<String>> =
        targetJob.configuredJob?.paramAliases.orEmpty()
            .entries
            .groupBy({ it.value }, { it.key })
            .mapValues { (_, shortNames) -> shortNames.sorted() }

    private fun renderParams(
        ctx: CliContext,
        profile: ResolvedProfileConfig,
        targetJob: ResolvedJobTarget,
        child: String?,
        entries: List<JobParamEntryJson>,
    ) {
        val targetLabel = if (child != null) "${targetJob.displayName}:$child" else targetJob.displayName
        when {
            ctx.global.json -> {
                val payload =
                    JobParamsJson(
                        profile = profile.name,
                        job = targetJob.displayName,
                        jenkinsPath = targetJob.jenkinsPath,
                        child = child,
                        parameters = entries,
                    )
                echoMachine(JsonCodec.encode(JobParamsJson.serializer(), payload))
            }

            ctx.global.quiet -> entries.forEach { echoMachine(it.name) }

            entries.isEmpty() ->
                echo(
                    "No parameterDefinitions registered for '$targetLabel'. " +
                        "If this is an unbuilt branch or newly added Jenkinsfile parameter, run a build once to register parameters.",
                )

            else -> {
                val columns =
                    listOf(
                        TableColumn("NAME"),
                        TableColumn("TYPE"),
                        TableColumn("DEFAULT"),
                        TableColumn("CHOICES"),
                        TableColumn("ALIASES"),
                        TableColumn("DESCRIPTION", truncatable = true),
                    )
                echoStyled(ctx.tableFormatter().render(columns, entries.map(::toParamRow)))
            }
        }
    }

    private fun toParamRow(p: JobParamEntryJson): List<TableCell> {
        val defaultDisplay = if (p.isPassword) "<password>" else (p.defaultValue ?: "-")
        val choicesDisplay = if (p.choices.isNotEmpty()) p.choices.joinToString(",") else "-"
        val aliasesDisplay = if (p.paramAliases.isNotEmpty()) p.paramAliases.joinToString(",") else "-"
        val descDisplay = p.description ?: "-"
        return listOf(
            TableCell(p.name),
            TableCell(p.type, CellStyle.MUTED),
            TableCell(defaultDisplay),
            TableCell(choicesDisplay),
            TableCell(aliasesDisplay),
            TableCell(descDisplay),
        )
    }
}

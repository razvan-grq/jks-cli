package io.jnkscli.cli

import com.github.ajalt.clikt.core.NoOpCliktCommand
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import io.jnkscli.core.config.ConfigLoader
import io.jnkscli.core.config.ResolvedProfileConfig
import io.jnkscli.core.io.JsonCodec
import io.jnkscli.core.model.Spec

class ProfileCommand : NoOpCliktCommand(name = "profile") {
    init {
        subcommands(
            ProfileListCommand(),
            ProfileUseCommand(),
        )
    }
}

@Spec("CONFIG-05", "CONFIG-02", "CLI-06", "CLI-07")
class ProfileListCommand : JnksSubcommand(name = "list") {
    override fun run() {
        val ctx = effectiveContext()
        val config = ctx.loadAllConfigWithWarnings()
        val entries =
            config.profiles.values
                .sortedBy(ResolvedProfileConfig::name)
                .map { profile ->
                    ProfileEntryJson(
                        name = profile.name,
                        url = profile.url,
                        user = profile.user,
                        jobCount = profile.jobs.size,
                        isDefault = profile.name == config.defaultProfile,
                    )
                }

        when {
            ctx.global.json -> {
                val payload = ProfileListJson(defaultProfile = config.defaultProfile, profiles = entries)
                echoMachine(JsonCodec.encode(ProfileListJson.serializer(), payload))
            }

            ctx.global.quiet -> entries.forEach { echoMachine(it.name) }

            entries.isEmpty() ->
                echo("No profiles configured in '${config.configDir}'. Run 'jnks auth login' to create one.")

            else -> {
                val columns =
                    listOf(
                        TableColumn("DEFAULT"),
                        TableColumn("PROFILE"),
                        TableColumn("USER"),
                        TableColumn("URL", truncatable = true),
                        TableColumn("JOBS"),
                    )
                val rows =
                    entries.map { entry ->
                        listOf(
                            TableCell(if (entry.isDefault) "*" else "", if (entry.isDefault) CellStyle.SUCCESS else CellStyle.PLAIN),
                            TableCell(entry.name),
                            TableCell(entry.user),
                            TableCell(entry.url),
                            TableCell(entry.jobCount.toString()),
                        )
                    }
                echoStyled(ctx.tableFormatter().render(columns, rows))
            }
        }
    }
}

@Spec("CONFIG-05")
class ProfileUseCommand : JnksSubcommand(name = "use") {
    private val name by argument(name = "name", help = "Profile name to set as default")

    override fun run() {
        val ctx = effectiveContext()
        ConfigLoader.setDefaultProfile(ctx.configDir(), name)

        when {
            ctx.global.json ->
                echoMachine(JsonCodec.encode(ProfileUseJson.serializer(), ProfileUseJson(defaultProfile = name)))

            ctx.global.quiet -> echoMachine(name)

            else -> echo("Default profile set to '$name'.")
        }
    }
}

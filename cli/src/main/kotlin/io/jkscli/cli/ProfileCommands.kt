package io.jkscli.cli

import com.github.ajalt.clikt.core.NoOpCliktCommand
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import io.jkscli.core.config.ConfigLoader
import io.jkscli.core.io.JsonCodec
import io.jkscli.core.model.Spec

class ProfileCommand : NoOpCliktCommand(name = "profile") {
    init {
        subcommands(
            ProfileListCommand(),
            ProfileUseCommand(),
        )
    }
}

@Spec("CONFIG-05", "CONFIG-02")
class ProfileListCommand : JksSubcommand(name = "list") {
    override fun run() {
        val ctx = effectiveContext()
        val config = ctx.loadAllConfigWithWarnings()
        val entries =
            config.profiles.values
                .sortedBy { it.name }
                .map { profile ->
                    ProfileEntryJson(
                        name = profile.name,
                        url = profile.url,
                        user = profile.user,
                        jobCount = profile.jobs.size,
                        isDefault = profile.name == config.defaultProfile,
                    )
                }

        if (ctx.global.json) {
            val payload = ProfileListJson(defaultProfile = config.defaultProfile, profiles = entries)
            echo(JsonCodec.encode(ProfileListJson.serializer(), payload))
            return
        }

        if (ctx.global.quiet) {
            entries.forEach { echo(it.name) }
            return
        }

        if (entries.isEmpty()) {
            echo("No profiles configured in '${config.configDir}'. Run 'jks auth login' to create one.")
            return
        }

        for (entry in entries) {
            val marker = if (entry.isDefault) "*" else " "
            echo("$marker ${entry.name}\t${entry.user}\t${entry.url} (${entry.jobCount} jobs)")
        }
    }
}

@Spec("CONFIG-05")
class ProfileUseCommand : JksSubcommand(name = "use") {
    private val name by argument(name = "name", help = "Profile name to set as default")

    override fun run() {
        val ctx = effectiveContext()
        ConfigLoader.setDefaultProfile(ctx.configDir(), name)

        when {
            ctx.global.json ->
                echo(JsonCodec.encode(ProfileUseJson.serializer(), ProfileUseJson(defaultProfile = name)))

            ctx.global.quiet -> echo(name)

            else -> echo("Default profile set to '$name'.")
        }
    }
}

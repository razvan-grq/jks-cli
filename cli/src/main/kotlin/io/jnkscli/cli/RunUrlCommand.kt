package io.jnkscli.cli

import com.github.ajalt.clikt.parameters.arguments.argument
import io.jnkscli.core.io.JsonCodec
import io.jnkscli.core.model.JenkinsJobPath
import io.jnkscli.core.model.Spec

/** Prints the Jenkins page of a build without asking Jenkins (`COMMANDS-13`). */
@Spec("COMMANDS-13")
class RunUrlCommand : JnksSubcommand(name = "url") {
    private val runArg by argument(name = "run", help = RUN_ID_ARG_HELP)

    override fun run() {
        val ctx = effectiveContext()
        val input = ctx.resolveRunInput(runArg)
        val runId = input.runId.withoutProfile().canonical()
        val number = requireBuildNumber(input, "Queued run '$runId' has no page yet. Try again once the build has started.")
        val path = JenkinsJobPath.of(input.jenkinsJobPath).toBuildUrlPath(number, input.runId.child)
        val url = "${input.profile.url}/$path/"
        if (ctx.global.json) {
            val payload = RunUrlJson(profile = input.profile.name, runId = runId, url = url)
            echoMachine(JsonCodec.encode(RunUrlJson.serializer(), payload))
        } else {
            echoMachine(url)
        }
    }
}

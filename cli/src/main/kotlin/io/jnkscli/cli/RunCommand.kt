package io.jnkscli.cli

import com.github.ajalt.clikt.core.NoOpCliktCommand
import com.github.ajalt.clikt.core.subcommands
import io.jnkscli.core.model.RunRef
import io.jnkscli.core.model.UsageException

internal const val RUN_ID_ARG_HELP: String = "Run ID or the link of a build in Jenkins"

internal fun requireBuildNumber(
    input: ResolvedRunInput,
    queuedErrorMessage: String,
): Int =
    (input.runId.ref as? RunRef.BuildNumber)?.number
        ?: throw UsageException(queuedErrorMessage)

class RunCommand(
    readOnly: Boolean = false,
) : NoOpCliktCommand(name = "run") {
    init {
        val commands =
            buildList {
                add(RunListCommand())
                add(RunViewCommand())
                add(RunWatchCommand())
                add(RunLogCommand())
                add(RunParamsCommand())
                add(RunArtifactsCommand())
                add(RunDownloadCommand())
                add(RunSaveCommand())
                add(RunUrlCommand())
                if (!readOnly) {
                    add(RunStartCommand())
                }
            }
        subcommands(commands)
    }
}

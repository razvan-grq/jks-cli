package io.jkscli.cli

import com.github.ajalt.clikt.core.NoOpCliktCommand
import com.github.ajalt.clikt.core.subcommands
import io.jkscli.core.model.RunRef
import io.jkscli.core.model.UsageException

internal const val RUN_ID_ARG_HELP: String = "Run identifier"

internal fun requireBuildNumber(
    input: ResolvedRunInput,
    queuedErrorMessage: String,
): Int =
    (input.runId.ref as? RunRef.BuildNumber)?.number
        ?: throw UsageException(queuedErrorMessage)

class RunCommand : NoOpCliktCommand(name = "run") {
    init {
        subcommands(
            RunListCommand(),
            RunViewCommand(),
            RunWatchCommand(),
            RunLogCommand(),
            RunParamsCommand(),
            RunArtifactsCommand(),
            RunDownloadCommand(),
            RunSaveCommand(),
            RunStartCommand(),
        )
    }
}

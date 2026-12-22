package io.jnkscli.cli

import io.jnkscli.core.model.ExitCode
import io.jnkscli.core.model.Spec
import kotlin.system.exitProcess

/**
 * Read-only edition entrypoint (`-PjnksEdition=readonly`, default for `vX.Y.Z` release tags):
 * never registers `run start` or `api`, so no command reaches the build-triggering code. That code
 * is still part of the binary (`RELEASE-03`).
 */
@Spec("RELEASE-03")
fun main(args: Array<String>) {
    val exitCode = executeWithExitTrap(JnksCommand(readOnly = true), args)
    if (exitCode != ExitCode.SUCCESS.code) {
        exitProcess(exitCode)
    }
}

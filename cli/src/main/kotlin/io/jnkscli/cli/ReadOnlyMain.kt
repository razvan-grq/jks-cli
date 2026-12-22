package io.jnkscli.cli

import io.jnkscli.core.model.ExitCode
import io.jnkscli.core.model.Spec
import kotlin.system.exitProcess

/**
 * Read-only edition entrypoint (`-PjnksEdition=readonly`, default for `vX.Y.Z` release tags):
 * omits `run start` and `api` at compile time so GraalVM Native Image dead-code-eliminates
 * all build-triggering / HTTP `POST` paths (`RELEASE-03`).
 */
@Spec("RELEASE-03")
fun main(args: Array<String>) {
    val exitCode = executeWithExitTrap(JnksCommand(readOnly = true), args)
    if (exitCode != ExitCode.SUCCESS.code) {
        exitProcess(exitCode)
    }
}

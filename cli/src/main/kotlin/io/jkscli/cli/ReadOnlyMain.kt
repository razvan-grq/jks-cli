package io.jkscli.cli

import io.jkscli.core.model.ExitCode
import io.jkscli.core.model.Spec
import kotlin.system.exitProcess

/**
 * Read-only edition entrypoint (`-PjksEdition=readonly`, default for `vX.Y.Z` release tags):
 * omits `run start` and `api` at compile time so GraalVM Native Image dead-code-eliminates
 * all build-triggering / HTTP `POST` paths (`RELEASE-03`).
 */
@Spec("RELEASE-03")
fun main(args: Array<String>) {
    val exitCode = executeWithExitTrap(JksCommand(readOnly = true), args)
    if (exitCode != ExitCode.SUCCESS.code) {
        exitProcess(exitCode)
    }
}

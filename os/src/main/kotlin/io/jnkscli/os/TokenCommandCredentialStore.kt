package io.jnkscli.os

import io.jnkscli.core.model.AuthException
import io.jnkscli.core.model.Credential
import io.jnkscli.core.model.CredentialBackend
import io.jnkscli.core.model.CredentialProvider
import io.jnkscli.core.model.IdentifierRules
import io.jnkscli.core.model.Origin
import io.jnkscli.core.model.ProcessRunner
import io.jnkscli.core.model.RuntimeJnksException
import io.jnkscli.core.model.Spec

/**
 * External secret helper [CredentialProvider] (`AUTH-08`).
 *
 * Executes an explicit argv list (`token_cmd`) directly via [ProcessRunner] (no shell interpolation),
 * trims stdout to a single-line API token, and binds it to the profile's expected [Origin] (`AUTH-01`).
 */
@Spec("AUTH-08", "AUTH-01")
class TokenCommandCredentialStore(
    private val backend: CredentialBackend.TokenCommand,
    private val processRunner: ProcessRunner,
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
) : CredentialProvider {
    constructor(
        command: List<String>,
        processRunner: ProcessRunner,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    ) : this(CredentialBackend.TokenCommand(command), processRunner, timeoutMillis)

    override fun load(
        profileName: String,
        expectedOrigin: Origin,
    ): Credential {
        IdentifierRules.validateProfileName(profileName)
        val command = backend.command
        val executable = command.first()
        val result =
            try {
                processRunner.run(command, timeoutMillis = timeoutMillis)
            } catch (e: RuntimeJnksException) {
                throw AuthException(
                    "Credential command '$executable' failed for profile '$profileName': ${e.message}",
                    e,
                )
            }

        if (result.exitCode != 0) {
            throw AuthException(
                "Credential command '$executable' exited with status ${result.exitCode} for profile '$profileName'",
            )
        }

        val token = result.stdout.trim()
        if (token.isEmpty()) {
            throw AuthException("Credential command '$executable' returned an empty token for profile '$profileName'")
        }
        if ('\n' in token || '\r' in token) {
            throw AuthException(
                "Credential command '$executable' returned multi-line output for profile '$profileName'",
            )
        }
        return Credential(origin = expectedOrigin, token = token)
    }

    companion object {
        const val DEFAULT_TIMEOUT_MILLIS: Long = 15_000L
    }
}

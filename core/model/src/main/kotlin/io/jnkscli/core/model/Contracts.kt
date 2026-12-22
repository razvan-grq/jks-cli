package io.jnkscli.core.model

/**
 * Origin-bound Jenkins API credential (`AUTH-01`).
 * `toString()` intentionally redacts [token] so secrets never leak into logs or exceptions.
 */
@Spec("AUTH-01")
data class Credential(
    val origin: Origin,
    val token: String,
) {
    init {
        if (token.isBlank()) {
            throw AuthException("API token cannot be blank")
        }
        if ('\n' in token || '\r' in token) {
            throw AuthException("API token cannot contain newline characters")
        }
    }

    override fun toString(): String = "Credential(origin=${origin.canonical()}, token=<redacted>)"

    companion object {
        /**
         * Parses [rawOrigin] and enforces exact `AUTH-01` origin equality against [expectedOrigin].
         */
        fun parseAndVerifyOrigin(
            profileName: String,
            rawOrigin: String,
            expectedOrigin: Origin,
            token: String,
            sourceLabel: String = "Stored credential",
        ): Credential {
            val storedOrigin =
                try {
                    Origin.parse(rawOrigin)
                } catch (e: UsageException) {
                    throw AuthException(
                        "$sourceLabel for profile '$profileName' has invalid origin '$rawOrigin'",
                        e,
                    )
                }

            if (storedOrigin != expectedOrigin) {
                throw AuthException(
                    "Credential origin mismatch for profile '$profileName': " +
                        "stored token is bound to '${storedOrigin.canonical()}', " +
                        "but profile URL origin is '${expectedOrigin.canonical()}'. " +
                        "Refusing to send token (run 'jnks auth login -P $profileName' to re-bind).",
                )
            }
            return Credential(origin = storedOrigin, token = token)
        }
    }
}

/**
 * Read-only credential lookup contract (`AUTH-01`, `AUTH-08`) implemented by both static stores
 * and dynamic external helpers (`token_cmd`).
 */
@Spec("AUTH-01", "AUTH-08")
interface CredentialProvider {
    fun load(
        profileName: String,
        expectedOrigin: Origin,
    ): Credential?
}

/**
 * Writable credential store contract (`AUTH-01`, `AUTH-08`) supporting `jnks auth login` and `logout`.
 */
@Spec("AUTH-01", "AUTH-08")
interface CredentialStore : CredentialProvider {
    fun save(
        profileName: String,
        credential: Credential,
    )

    fun delete(profileName: String): Boolean
}

data class ProcessResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
)

interface ProcessRunner {
    fun run(
        command: List<String>,
        workingDir: String? = null,
        timeoutMillis: Long = 10_000L,
    ): ProcessResult

    /**
     * Executes [command] while streaming [stdin] as UTF-8 to the child process before closing its
     * input stream, avoiding passing sensitive values (such as API tokens) on process command lines.
     */
    fun runWithInput(
        command: List<String>,
        stdin: String,
        workingDir: String? = null,
        timeoutMillis: Long = 10_000L,
    ): ProcessResult = run(command, workingDir, timeoutMillis)
}

data class GitContext(
    val normalizedRemoteUrl: String? = null,
    val ambiguousRemotes: List<String> = emptyList(),
    val localBranch: String? = null,
    val upstreamBranch: String? = null,
    val upstreamMismatchWarning: String? = null,
    val detachedHead: Boolean = false,
)

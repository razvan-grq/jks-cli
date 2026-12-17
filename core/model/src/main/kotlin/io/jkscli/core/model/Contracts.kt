package io.jkscli.core.model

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
    }

    override fun toString(): String = "Credential(origin=${origin.canonical()}, token=<redacted>)"
}

interface CredentialStore {
    fun load(
        profileName: String,
        expectedOrigin: Origin,
    ): Credential?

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
}

data class GitContext(
    val normalizedRemoteUrl: String? = null,
    val ambiguousRemotes: List<String> = emptyList(),
    val localBranch: String? = null,
    val upstreamBranch: String? = null,
    val upstreamMismatchWarning: String? = null,
    val detachedHead: Boolean = false,
)

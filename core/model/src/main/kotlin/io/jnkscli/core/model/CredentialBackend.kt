package io.jnkscli.core.model

/**
 * Configured credential storage/retrieval backend for a profile (`AUTH-01`, `AUTH-08`).
 *
 * Every backend preserves `AUTH-01` origin binding and never echoes tokens into logs or errors.
 */
@Spec("AUTH-08")
sealed interface CredentialBackend {
    val wireName: String
    val displayName: String

    /**
     * Backends that persist credentials written by `jnks auth login` and removed by `jnks auth logout`.
     */
    sealed interface Storable : CredentialBackend

    data object File : Storable {
        override val wireName: String = "file"
        override val displayName: String = "file"
    }

    data object Keychain : Storable {
        override val wireName: String = "keychain"
        override val displayName: String = "OS keychain"
    }

    @ConsistentCopyVisibility
    data class TokenCommand private constructor(
        val command: List<String>,
    ) : CredentialBackend {
        init {
            requireUsage(command.isNotEmpty() && command.first().isNotBlank()) {
                "token_cmd must be a non-empty command list with a non-blank executable"
            }
        }

        override val wireName: String = "token_cmd"
        override val displayName: String = "token_cmd"

        companion object {
            operator fun invoke(command: List<String>): TokenCommand = TokenCommand(command.toList())
        }
    }
}

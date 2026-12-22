package io.jnkscli.core.model

import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.contract

/**
 * Domain guard helpers mirroring stdlib `require` / `requireNotNull`, throwing typed [JnksException]
 * subclasses so callers retain Kotlin smart-casts while mapping directly to `CLI-01` exit codes.
 */
@OptIn(ExperimentalContracts::class)
inline fun requireUsage(
    condition: Boolean,
    lazyMessage: () -> String,
) {
    contract {
        returns() implies condition
    }
    if (!condition) {
        throw UsageException(lazyMessage())
    }
}

@OptIn(ExperimentalContracts::class)
inline fun <T : Any> requireNotNullUsage(
    value: T?,
    lazyMessage: () -> String,
): T {
    contract {
        returns() implies (value != null)
    }
    return value ?: throw UsageException(lazyMessage())
}

@OptIn(ExperimentalContracts::class)
inline fun requireSafety(
    condition: Boolean,
    lazyMessage: () -> String,
) {
    contract {
        returns() implies condition
    }
    if (!condition) {
        throw SafetyException(lazyMessage())
    }
}

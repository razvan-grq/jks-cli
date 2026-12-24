package io.jnkscli.core.model

import io.jnkscli.core.text.AsciiTables

/**
 * Validation rules for profile names and job aliases (`CONFIG-03`, `NAMING-01`).
 */
@Spec("CONFIG-03", "NAMING-01")
object IdentifierRules {
    fun isValidName(name: String): Boolean = AsciiTables.isIdentifier(name)

    /** Where `<profile>@` ends, or -1. Profile names have no slash, so an `@` after one belongs to a job path. */
    internal fun profileSeparatorIndex(reference: String): Int = reference.substringBefore('/').indexOf('@')

    fun validateProfileName(name: String): String {
        if (!isValidName(name)) {
            throw UsageException(
                "Invalid profile name '$name': must match [a-zA-Z0-9._-]+",
            )
        }
        if (name.endsWith(".aliases", ignoreCase = true)) {
            throw UsageException(
                "Invalid profile name '$name': names ending in '.aliases' are reserved for companion alias files",
            )
        }
        return name
    }

    fun validateJobAlias(alias: String): String {
        if (!isValidName(alias)) {
            throw UsageException(
                "Invalid job alias '$alias': must match [a-zA-Z0-9._-]+",
            )
        }
        return alias
    }
}

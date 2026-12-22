package io.jnkscli.core.text

/**
 * Null-safe text, glob, and diagnostic helpers shared across all `jnkscli` modules.
 */
fun String?.nullIfBlank(): String? = this?.takeIf(String::isNotBlank)

fun String?.trimmedOrNull(): String? = this?.trim()?.takeIf(String::isNotEmpty)

infix fun String.matchesGlob(pattern: String): Boolean = GlobMatcher.matches(pattern, this)

fun Throwable.displayMessage(fallback: String): String =
    message.nullIfBlank() ?: this::class.simpleName ?: fallback

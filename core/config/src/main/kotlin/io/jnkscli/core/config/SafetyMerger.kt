package io.jnkscli.core.config

import io.jnkscli.core.model.Spec
import io.jnkscli.core.text.GlobMatcher
import io.jnkscli.core.text.trimmedOrNull

/**
 * Safety merge semantics and glob matching (`CONFIG-06`, `TRIGGER-06`):
 * - `protected_branches` patterns are union-additive (a profile/job can never clear shared rules).
 * - `protected_params` keys are union-additive; for the same parameter defined at multiple levels,
 *   `safe_values` are intersected (a lower level can only tighten, never widen, allowed values).
 */
@Spec("CONFIG-06", "TRIGGER-06")
object SafetyMerger {
    fun mergeProtectedBranches(vararg levels: Collection<String>): Set<String> =
        buildSet {
            for (level in levels) {
                for (pattern in level) {
                    pattern.trimmedOrNull()?.let(::add)
                }
            }
        }

    fun mergeProtectedParams(vararg levels: Map<String, Set<String>>): Map<String, Set<String>> =
        buildMap {
            for (level in levels) {
                for ((paramName, safeValues) in level) {
                    val existing = this[paramName]
                    this[paramName] = existing?.intersect(safeValues) ?: safeValues.toSet()
                }
            }
        }

    fun matchesGlob(
        pattern: String,
        value: String,
        ignoreCase: Boolean = false,
    ): Boolean = GlobMatcher.matches(pattern, value, ignoreCase = ignoreCase)

    fun isProtectedBranch(
        branch: String,
        patterns: Collection<String>,
    ): Boolean = patterns.any { GlobMatcher.matches(it, branch, ignoreCase = true) }
}

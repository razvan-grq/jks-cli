package io.jkscli.core.config

import io.jkscli.core.model.Spec
import io.jkscli.core.text.GlobMatcher

/**
 * Safety merge semantics and glob matching (`CONFIG-06`, `TRIGGER-06`):
 * - `protected_branches` patterns are union-additive (a profile/job can never clear shared rules).
 * - `protected_params` keys are union-additive; for the same parameter defined at multiple levels,
 *   `safe_values` are intersected (a lower level can only tighten, never widen, allowed values).
 */
@Spec("CONFIG-06", "TRIGGER-06")
object SafetyMerger {
    fun mergeProtectedBranches(vararg levels: Collection<String>): Set<String> {
        val result = LinkedHashSet<String>()
        for (level in levels) {
            for (pattern in level) {
                val trimmed = pattern.trim()
                if (trimmed.isNotEmpty()) {
                    result.add(trimmed)
                }
            }
        }
        return result
    }

    fun mergeProtectedParams(vararg levels: Map<String, Set<String>>): Map<String, Set<String>> {
        val result = LinkedHashMap<String, Set<String>>()
        for (level in levels) {
            for ((paramName, safeValues) in level) {
                val existing = result[paramName]
                result[paramName] =
                    if (existing == null) {
                        LinkedHashSet(safeValues)
                    } else {
                        existing.intersect(safeValues)
                    }
            }
        }
        return result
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

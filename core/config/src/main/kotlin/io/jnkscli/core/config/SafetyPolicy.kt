package io.jnkscli.core.config

import io.jnkscli.core.model.Spec

/**
 * Immutable safety guard rules (`protected_branches` + `protected_params`) supporting monotonic
 * tightening via [tightenedWith] and branch checks via [protectsBranch] (`CONFIG-06`, `TRIGGER-06`).
 */
@Spec("CONFIG-06", "TRIGGER-06")
data class SafetyPolicy(
    val protectedBranches: Set<String> = emptySet(),
    val protectedParams: Map<String, Set<String>> = emptyMap(),
) {
    /**
     * Combines this policy with a narrower scope [other]:
     * - `protected_branches` are union-additive (a lower level can never clear shared patterns).
     * - `protected_params` keys are union-additive; shared keys intersect `safe_values`.
     */
    infix fun tightenedWith(other: SafetyPolicy): SafetyPolicy =
        SafetyPolicy(
            protectedBranches = SafetyMerger.mergeProtectedBranches(protectedBranches, other.protectedBranches),
            protectedParams = SafetyMerger.mergeProtectedParams(protectedParams, other.protectedParams),
        )

    infix fun protectsBranch(branch: String): Boolean =
        SafetyMerger.isProtectedBranch(branch, protectedBranches)

    companion object {
        val EMPTY: SafetyPolicy = SafetyPolicy()

        fun fromYaml(
            protectedBranches: Collection<String>,
            protectedParams: Map<String, ProtectedParamRuleYaml>,
        ): SafetyPolicy =
            SafetyPolicy(
                protectedBranches = SafetyMerger.mergeProtectedBranches(protectedBranches),
                protectedParams = protectedParams.mapValues { (_, rule) -> rule.safeValues.toSet() },
            )
    }
}

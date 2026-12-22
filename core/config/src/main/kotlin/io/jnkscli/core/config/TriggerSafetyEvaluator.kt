package io.jnkscli.core.config

import io.jnkscli.core.model.ParameterDefinition
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.requireSafety
import io.jnkscli.core.text.trimmedOrNull

private data class BranchSafetyOutcome(
    val warnings: List<String> = emptyList(),
    val violations: List<String> = emptyList(),
)

/**
 * Pure pre-flight validation and safety guard evaluator for `run start` and `run start --dry-run`
 * (`TRIGGER-03`, `TRIGGER-06`, `TRIGGER-07`).
 *
 * Permits unlisted jobs only when `allow_unlisted_jobs: true`; refuses `triggerable: false`,
 * unknown MR/PR sources, protected branches, unverifiable server-side defaults, and unsafe values
 * unless `--allow-protected` (plus an interactive TTY when required) is granted.
 */
@Spec("TRIGGER-03", "TRIGGER-06", "TRIGGER-07")
object TriggerSafetyEvaluator {
    fun evaluate(request: TriggerEvaluationRequest): TriggerEvaluationResult {
        enforceTriggerability(request.profile, request.configuredJob, request.jenkinsJobPath)

        val safetyPolicy = request.configuredJob?.safetyPolicy ?: request.profile.safetyPolicy
        val passwordParamNames =
            buildSet {
                for (def in request.parameterDefinitions) {
                    if (def.isPassword) add(def.name)
                }
            }

        val validated =
            TriggerParameterValidator.validateAndMerge(
                definitions = request.parameterDefinitions,
                requestedParams = request.requestedParams,
                protectedParams = safetyPolicy.protectedParams,
            )

        val branchOutcome = evaluateBranchSafety(request, safetyPolicy)
        val paramViolations =
            collectProtectedParamViolations(
                request = request,
                protectedParams = safetyPolicy.protectedParams,
                effectiveParams = validated.effectiveParams,
                passwordParamNames = passwordParamNames,
            )
        val violations = branchOutcome.violations + paramViolations
        val requiresTtyConfirmation =
            if (violations.isEmpty()) {
                false
            } else {
                enforceProtectedOverride(request, violations)
            }

        return TriggerEvaluationResult(
            useBuildWithParameters = validated.useBuildWithParameters,
            effectiveParams = validated.effectiveParams,
            passwordParamNames = passwordParamNames,
            warnings = validated.warnings + branchOutcome.warnings,
            protectedViolations = violations,
            requiresTtyConfirmation = requiresTtyConfirmation,
        )
    }

    fun enforceTriggerability(
        profile: ResolvedProfileConfig,
        configuredJob: ResolvedJobConfig?,
        jenkinsJobPath: String,
    ) {
        // TRIGGER-07: refuse unlisted jobs unless allow_unlisted_jobs: true, and refuse triggerable: false.
        requireSafety(configuredJob != null || profile.allowUnlistedJobs) {
            "Refused: job '$jenkinsJobPath' is not listed in profile '${profile.name}' " +
                "(configure it under 'jobs:' or set 'allow_unlisted_jobs: true')."
        }
        if (configuredJob != null) {
            requireSafety(configuredJob.triggerable) {
                "Refused: job '${configuredJob.alias}' (${configuredJob.path}) has 'triggerable: false' " +
                    "in profile '${profile.name}'."
            }
        }
    }

    private fun evaluateBranchSafety(
        request: TriggerEvaluationRequest,
        safetyPolicy: SafetyPolicy,
    ): BranchSafetyOutcome {
        val branch = request.effectiveBranch.trimmedOrNull()
        // TRIGGER-06: on an MR/PR, fail closed when Jenkins omits the source branch before checking protected_branches.
        val sourceIsUnverified = request.isChangeRequest && (!request.changeRequestSourceKnown || branch == null)
        return when {
            sourceIsUnverified ->
                BranchSafetyOutcome(
                    warnings =
                        listOf(
                            "Warning: MR/PR source branch could not be determined from Jenkins metadata; " +
                                "protected_branches cannot be verified.",
                        ),
                    violations =
                        listOf(
                            "MR/PR source branch is unknown (pass --allow-protected to proceed or --branch-job to target the branch job)",
                        ),
                )

            branch != null && (safetyPolicy protectsBranch branch) ->
                BranchSafetyOutcome(violations = listOf("branch '$branch' matches protected_branches"))

            else -> BranchSafetyOutcome()
        }
    }

    private fun collectProtectedParamViolations(
        request: TriggerEvaluationRequest,
        protectedParams: Map<String, Set<String>>,
        effectiveParams: Map<String, String>,
        passwordParamNames: Set<String>,
    ): List<String> {
        val definedParamNames = request.parameterDefinitions.mapTo(HashSet(), ParameterDefinition::name)
        return protectedParams.mapNotNull { (paramName, safeValues) ->
            if (paramName !in effectiveParams && paramName !in definedParamNames) {
                null
            } else {
                evaluateProtectedParam(
                    paramName = paramName,
                    safeValues = safeValues,
                    isPassword = paramName in passwordParamNames,
                    effectiveParams = effectiveParams,
                    requestedParams = request.requestedParams,
                )
            }
        }
    }

    private fun evaluateProtectedParam(
        paramName: String,
        safeValues: Set<String>,
        isPassword: Boolean,
        effectiveParams: Map<String, String>,
        requestedParams: Map<String, String>,
    ): String? {
        if (paramName !in effectiveParams && paramName !in requestedParams) {
            // TRIGGER-06: Jenkins masks password defaults and omits non-scalar defaults; fail closed instead of coercing to "".
            val kindLabel = if (isPassword) "protected password parameter" else "protected parameter"
            return "$kindLabel '$paramName' has an unverifiable server-side default"
        }
        val effectiveVal = effectiveParams[paramName] ?: ""
        if (effectiveVal in safeValues) return null
        val displayVal = if (isPassword) REDACTED_VALUE else effectiveVal
        val allowed = safeValues.sorted().joinToString(", ") { "'$it'" }.ifEmpty { "(none)" }
        return "parameter '$paramName'='$displayVal' is outside safe_values [$allowed]"
    }

    private fun enforceProtectedOverride(
        request: TriggerEvaluationRequest,
        violations: List<String>,
    ): Boolean {
        val summary = violations.joinToString("; ")
        val requiresTty = request.profile.requireTtyForProtected
        // TRIGGER-06: require explicit --allow-protected first, then interactive TTY presence when configured.
        requireSafety(request.allowProtected) {
            "Refused by safety guard ($summary). Pass --allow-protected to override."
        }
        requireSafety(!requiresTty || request.hasInteractiveTty) {
            "Refused: --allow-protected requires an interactive TTY confirmation " +
                "when 'require_tty_for_protected: true' ($summary)."
        }
        return requiresTty
    }
}

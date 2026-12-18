package io.jkscli.core.config

import io.jkscli.core.model.Spec
import io.jkscli.core.model.requireSafety
import io.jkscli.core.text.trimmedOrNull

/**
 * Pure pre-flight validation and safety guard evaluator for `run start` and `run start --dry-run`
 * (`TRIGGER-03`, `TRIGGER-06`, `TRIGGER-07`).
 */
@Spec("TRIGGER-03", "TRIGGER-06", "TRIGGER-07")
object TriggerSafetyEvaluator {
    fun evaluate(request: TriggerEvaluationRequest): TriggerEvaluationResult {
        enforceTriggerability(request.profile, request.configuredJob, request.jenkinsJobPath)

        val safetyPolicy = request.configuredJob?.safetyPolicy ?: request.profile.safetyPolicy
        val passwordParamNames = request.parameterDefinitions.filter { it.isPassword }.mapTo(LinkedHashSet()) { it.name }

        val validated =
            TriggerParameterValidator.validateAndMerge(
                definitions = request.parameterDefinitions,
                requestedParams = request.requestedParams,
                protectedParams = safetyPolicy.protectedParams,
            )

        val (branchWarnings, branchViolations) = evaluateBranchSafety(request, safetyPolicy)
        val paramViolations =
            collectProtectedParamViolations(
                request = request,
                protectedParams = safetyPolicy.protectedParams,
                effectiveParams = validated.effectiveParams,
                passwordParamNames = passwordParamNames,
            )
        val violations = branchViolations + paramViolations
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
            warnings = validated.warnings + branchWarnings,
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
    ): Pair<List<String>, List<String>> {
        val normalizedBranch = request.targetBranch.trimmedOrNull()
        // TRIGGER-06: fail-closed MR/PR source-branch check & protected_branches matching.
        return when {
            request.isChangeRequest && (!request.changeRequestSourceKnown || normalizedBranch == null) -> {
                val warning =
                    "Warning: MR/PR source branch could not be determined from Jenkins metadata; " +
                        "protected_branches cannot be verified."
                val violation =
                    "MR/PR source branch is unknown (pass --allow-protected to proceed or --branch-job to target the branch job)"
                listOf(warning) to listOf(violation)
            }

            normalizedBranch != null && (safetyPolicy protectsBranch normalizedBranch) ->
                emptyList<String>() to listOf("branch '$normalizedBranch' matches protected_branches")

            else -> emptyList<String>() to emptyList()
        }
    }

    private fun collectProtectedParamViolations(
        request: TriggerEvaluationRequest,
        protectedParams: Map<String, Set<String>>,
        effectiveParams: Map<String, String>,
        passwordParamNames: Set<String>,
    ): List<String> {
        val defsByName = request.parameterDefinitions.associateBy { it.name }
        return protectedParams.mapNotNull { (paramName, safeValues) ->
            if (paramName !in effectiveParams && paramName !in defsByName) {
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
            // TRIGGER-06: Jenkins masks password defaults and omits non-scalar defaults (e.g. RunParameterDefinition);
            // fail closed instead of coercing an unknown server-side default to "".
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
        requireSafety(request.allowProtected) {
            "Refused by safety guard ($summary). Pass --allow-protected to override."
        }
        requireSafety(!request.profile.requireTtyForProtected || request.hasInteractiveTty) {
            "Refused: --allow-protected requires an interactive TTY confirmation " +
                "when 'require_tty_for_protected: true' ($summary)."
        }
        return request.profile.requireTtyForProtected
    }
}

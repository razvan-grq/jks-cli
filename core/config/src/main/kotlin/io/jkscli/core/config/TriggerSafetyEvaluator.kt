package io.jkscli.core.config

import io.jkscli.core.model.ParameterDefinition
import io.jkscli.core.model.SafetyException
import io.jkscli.core.model.Spec
import io.jkscli.core.model.UsageException

private const val REDACTED_VALUE = "<redacted>"

data class TriggerEvaluationRequest(
    val profile: ResolvedProfileConfig,
    val configuredJob: ResolvedJobConfig?,
    val jenkinsJobPath: String,
    val targetBranch: String? = null,
    val isChangeRequest: Boolean = false,
    val changeRequestSourceKnown: Boolean = true,
    val parameterDefinitions: List<ParameterDefinition> = emptyList(),
    val requestedParams: Map<String, String> = emptyMap(),
    val allowProtected: Boolean = false,
    val hasInteractiveTty: Boolean = false,
) {
    override fun toString(): String =
        "TriggerEvaluationRequest(profile=${profile.name}, jenkinsJobPath=$jenkinsJobPath, " +
            "targetBranch=$targetBranch, isChangeRequest=$isChangeRequest, " +
            "requestedParamKeys=${requestedParams.keys}, allowProtected=$allowProtected)"
}

data class TriggerEvaluationResult(
    val useBuildWithParameters: Boolean,
    val effectiveParams: Map<String, String>,
    val passwordParamNames: Set<String> = emptySet(),
    val warnings: List<String> = emptyList(),
    val protectedViolations: List<String> = emptyList(),
    val requiresTtyConfirmation: Boolean = false,
) {
    fun redactedEffectiveParams(): Map<String, String> =
        if (passwordParamNames.isEmpty()) {
            effectiveParams
        } else {
            effectiveParams.mapValues { (k, v) -> if (k in passwordParamNames) REDACTED_VALUE else v }
        }

    override fun toString(): String =
        "TriggerEvaluationResult(useBuildWithParameters=$useBuildWithParameters, " +
            "effectiveParams=${redactedEffectiveParams()}, " +
            "warnings=$warnings, protectedViolations=$protectedViolations, " +
            "requiresTtyConfirmation=$requiresTtyConfirmation)"
}

/**
 * Pure pre-flight validation and safety guard evaluator for `run start` and `run start --dry-run`
 * (`TRIGGER-03`, `TRIGGER-06`, `TRIGGER-07`).
 */
@Spec("TRIGGER-03", "TRIGGER-06", "TRIGGER-07")
object TriggerSafetyEvaluator {
    fun evaluate(request: TriggerEvaluationRequest): TriggerEvaluationResult {
        enforceTriggerability(request.profile, request.configuredJob, request.jenkinsJobPath)

        val warnings = mutableListOf<String>()
        val protectedBranches = request.configuredJob?.protectedBranches ?: request.profile.protectedBranches
        val protectedParams = request.configuredJob?.protectedParams ?: request.profile.protectedParams
        val passwordParamNames = request.parameterDefinitions.filter { it.isPassword }.mapTo(LinkedHashSet()) { it.name }

        val (useBuildWithParameters, effectiveParams) =
            validateAndMergeParameters(
                definitions = request.parameterDefinitions,
                requestedParams = request.requestedParams,
                protectedParams = protectedParams,
                warnings = warnings,
            )

        val violations =
            collectSafetyViolations(
                request = request,
                protectedBranches = protectedBranches,
                protectedParams = protectedParams,
                effectiveParams = effectiveParams,
                passwordParamNames = passwordParamNames,
                warnings = warnings,
            )

        val requiresTtyConfirmation =
            if (violations.isEmpty()) {
                false
            } else {
                enforceProtectedOverride(request, violations)
            }

        return TriggerEvaluationResult(
            useBuildWithParameters = useBuildWithParameters,
            effectiveParams = effectiveParams,
            passwordParamNames = passwordParamNames,
            warnings = warnings,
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
        if (configuredJob == null && !profile.allowUnlistedJobs) {
            throw SafetyException(
                "Refused: job '$jenkinsJobPath' is not listed in profile '${profile.name}' " +
                    "(configure it under 'jobs:' or set 'allow_unlisted_jobs: true').",
            )
        }
        if (configuredJob != null && !configuredJob.triggerable) {
            throw SafetyException(
                "Refused: job '${configuredJob.alias}' (${configuredJob.path}) has 'triggerable: false' " +
                    "in profile '${profile.name}'.",
            )
        }
    }

    private fun validateAndMergeParameters(
        definitions: List<ParameterDefinition>,
        requestedParams: Map<String, String>,
        protectedParams: Map<String, Set<String>>,
        warnings: MutableList<String>,
    ): Pair<Boolean, Map<String, String>> {
        // TRIGGER-03: unparameterized or unbuilt branch handling.
        if (definitions.isEmpty()) {
            validateEmptyDefinitions(requestedParams, protectedParams, warnings)
            return false to emptyMap()
        }

        val defsByName = definitions.associateBy { it.name }
        rejectUnknownParameters(requestedParams, defsByName)
        val effective = buildEffectiveParameters(definitions, requestedParams)
        validateParameterValues(definitions, effective)
        return true to effective
    }

    private fun validateEmptyDefinitions(
        requestedParams: Map<String, String>,
        protectedParams: Map<String, Set<String>>,
        warnings: MutableList<String>,
    ) {
        if (requestedParams.isNotEmpty()) {
            val names = requestedParams.keys.joinToString(", ")
            throw UsageException(
                "Job has no registered parameterDefinitions, so parameters ($names) cannot be passed. " +
                    "If this is an unbuilt branch or a newly added Jenkinsfile parameter, run a bare 'jks run start' once to register parameters.",
            )
        }
        if (protectedParams.isNotEmpty()) {
            warnings.add(
                "Warning: job has no registered parameterDefinitions yet; protected_params cannot be verified before trigger.",
            )
        }
    }

    private fun rejectUnknownParameters(
        requestedParams: Map<String, String>,
        defsByName: Map<String, ParameterDefinition>,
    ) {
        for (paramName in requestedParams.keys) {
            if (paramName !in defsByName) {
                val known = defsByName.keys.sorted().joinToString(", ")
                throw UsageException(
                    "Unknown parameter '$paramName' (known: $known). " +
                        "Note: a newly added Jenkinsfile parameter requires one build before Jenkins registers it.",
                )
            }
        }
    }

    private fun buildEffectiveParameters(
        definitions: List<ParameterDefinition>,
        requestedParams: Map<String, String>,
    ): Map<String, String> {
        val effective = LinkedHashMap<String, String>()
        for (def in definitions) {
            val defaultVal = def.defaultValue ?: def.choices.firstOrNull()
            if (defaultVal != null) {
                effective[def.name] = defaultVal
            }
        }
        effective.putAll(requestedParams)
        return effective
    }

    private fun validateParameterValues(
        definitions: List<ParameterDefinition>,
        effective: Map<String, String>,
    ) {
        for (def in definitions) {
            val value = effective[def.name] ?: continue
            val displayVal = if (def.isPassword) REDACTED_VALUE else value
            if (def.choices.isNotEmpty() && value !in def.choices) {
                throw UsageException(
                    "Invalid value '$displayVal' for choice parameter '${def.name}'. " +
                        "Allowed choices: ${def.choices.joinToString(", ")}",
                )
            }
            if (def.type.contains("Boolean", ignoreCase = true) && !value.equals("true", ignoreCase = true) && !value.equals("false", ignoreCase = true)) {
                throw UsageException(
                    "Invalid value '$displayVal' for boolean parameter '${def.name}'. Expected 'true' or 'false'.",
                )
            }
        }
    }

    private fun collectSafetyViolations(
        request: TriggerEvaluationRequest,
        protectedBranches: Set<String>,
        protectedParams: Map<String, Set<String>>,
        effectiveParams: Map<String, String>,
        passwordParamNames: Set<String>,
        warnings: MutableList<String>,
    ): List<String> {
        val violations = mutableListOf<String>()
        val normalizedBranch = request.targetBranch?.trim()?.takeIf { it.isNotEmpty() }

        // TRIGGER-06: fail-closed MR/PR source-branch check & protected_branches matching.
        when {
            request.isChangeRequest && (!request.changeRequestSourceKnown || normalizedBranch == null) -> {
                warnings.add(
                    "Warning: MR/PR source branch could not be determined from Jenkins metadata; " +
                        "protected_branches cannot be verified.",
                )
                violations.add(
                    "MR/PR source branch is unknown (pass --allow-protected to proceed or --branch-job to target the branch job)",
                )
            }

            normalizedBranch != null && SafetyMerger.isProtectedBranch(normalizedBranch, protectedBranches) -> {
                violations.add("branch '$normalizedBranch' matches protected_branches")
            }
        }

        collectProtectedParamViolations(
            request = request,
            protectedParams = protectedParams,
            effectiveParams = effectiveParams,
            passwordParamNames = passwordParamNames,
            violations = violations,
        )
        return violations
    }

    private fun collectProtectedParamViolations(
        request: TriggerEvaluationRequest,
        protectedParams: Map<String, Set<String>>,
        effectiveParams: Map<String, String>,
        passwordParamNames: Set<String>,
        violations: MutableList<String>,
    ) {
        val defsByName = request.parameterDefinitions.associateBy { it.name }
        for ((paramName, safeValues) in protectedParams) {
            if (paramName !in effectiveParams && paramName !in defsByName) continue
            evaluateProtectedParam(
                paramName = paramName,
                safeValues = safeValues,
                isPassword = paramName in passwordParamNames,
                effectiveParams = effectiveParams,
                requestedParams = request.requestedParams,
            )?.let(violations::add)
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
        if (!request.allowProtected) {
            throw SafetyException(
                "Refused by safety guard ($summary). Pass --allow-protected to override.",
            )
        }
        if (request.profile.requireTtyForProtected && !request.hasInteractiveTty) {
            throw SafetyException(
                "Refused: --allow-protected requires an interactive TTY confirmation " +
                    "when 'require_tty_for_protected: true' ($summary).",
            )
        }
        return request.profile.requireTtyForProtected
    }
}

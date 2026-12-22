package io.jnkscli.core.config

import io.jnkscli.core.model.ParameterDefinition

internal const val REDACTED_VALUE = "<redacted>"

data class TriggerEvaluationRequest(
    val profile: ResolvedProfileConfig,
    val configuredJob: ResolvedJobConfig?,
    val jenkinsJobPath: String,
    val effectiveBranch: String? = null,
    val isChangeRequest: Boolean = false,
    val changeRequestSourceKnown: Boolean = true,
    val parameterDefinitions: List<ParameterDefinition> = emptyList(),
    val requestedParams: Map<String, String> = emptyMap(),
    val allowProtected: Boolean = false,
    val hasInteractiveTty: Boolean = false,
) {
    override fun toString(): String =
        "TriggerEvaluationRequest(profile=${profile.name}, jenkinsJobPath=$jenkinsJobPath, " +
            "effectiveBranch=$effectiveBranch, isChangeRequest=$isChangeRequest, " +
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

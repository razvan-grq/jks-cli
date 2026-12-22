package io.jnkscli.core.config

import io.jnkscli.core.model.ParameterDefinition
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.UsageException

internal data class ValidatedTriggerParameters(
    val useBuildWithParameters: Boolean,
    val effectiveParams: Map<String, String>,
    val warnings: List<String> = emptyList(),
)

/**
 * Validates requested trigger parameters against Jenkins `parameterDefinitions` and computes the
 * effective parameter map (`TRIGGER-03`).
 */
@Spec("TRIGGER-03")
internal object TriggerParameterValidator {
    fun validateAndMerge(
        definitions: List<ParameterDefinition>,
        requestedParams: Map<String, String>,
        protectedParams: Map<String, Set<String>>,
    ): ValidatedTriggerParameters {
        // TRIGGER-03: unparameterized or unbuilt branch handling.
        if (definitions.isEmpty()) {
            val warnings = validateEmptyDefinitions(requestedParams, protectedParams)
            return ValidatedTriggerParameters(
                useBuildWithParameters = false,
                effectiveParams = emptyMap(),
                warnings = warnings,
            )
        }

        val defsByName = definitions.associateBy(ParameterDefinition::name)
        rejectUnknownParameters(requestedParams, defsByName)
        val effective = buildEffectiveParameters(definitions, requestedParams)
        validateParameterValues(definitions, effective)
        return ValidatedTriggerParameters(
            useBuildWithParameters = true,
            effectiveParams = effective,
        )
    }

    private fun validateEmptyDefinitions(
        requestedParams: Map<String, String>,
        protectedParams: Map<String, Set<String>>,
    ): List<String> {
        if (requestedParams.isNotEmpty()) {
            val names = requestedParams.keys.joinToString(", ")
            throw UsageException(
                "Job has no registered parameterDefinitions, so parameters ($names) cannot be passed. " +
                    "If this is an unbuilt branch or a newly added Jenkinsfile parameter, run a bare 'jnks run start' once to register parameters.",
            )
        }
        return if (protectedParams.isNotEmpty()) {
            listOf(
                "Warning: job has no registered parameterDefinitions yet; protected_params cannot be verified before trigger.",
            )
        } else {
            emptyList()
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
    ): Map<String, String> =
        buildMap {
            for (def in definitions) {
                val defaultVal = def.defaultValue ?: def.choices.firstOrNull()
                if (defaultVal != null) {
                    put(def.name, defaultVal)
                }
            }
            putAll(requestedParams)
        }

    private fun validateParameterValues(
        definitions: List<ParameterDefinition>,
        effective: Map<String, String>,
    ) {
        for (def in definitions) {
            val value = effective[def.name] ?: continue
            validateSingleParameter(def, value)
        }
    }

    private fun validateSingleParameter(
        def: ParameterDefinition,
        value: String,
    ) {
        val displayVal = if (def.isPassword) REDACTED_VALUE else value
        if (def.choices.isNotEmpty() && value !in def.choices) {
            throw UsageException(
                "Invalid value '$displayVal' for choice parameter '${def.name}'. " +
                    "Allowed choices: ${def.choices.joinToString(", ")}",
            )
        }
        if (isBooleanParameter(def) && !isBooleanLiteral(value)) {
            throw UsageException(
                "Invalid value '$displayVal' for boolean parameter '${def.name}'. Expected 'true' or 'false'.",
            )
        }
    }

    private fun isBooleanParameter(def: ParameterDefinition): Boolean =
        def.type.contains("Boolean", ignoreCase = true)

    private fun isBooleanLiteral(value: String): Boolean =
        value.equals("true", ignoreCase = true) || value.equals("false", ignoreCase = true)
}

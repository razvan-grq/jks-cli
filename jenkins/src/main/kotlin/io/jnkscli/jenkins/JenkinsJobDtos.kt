package io.jnkscli.jenkins

import io.jnkscli.core.model.ChangeRequestInfo
import io.jnkscli.core.model.ParameterDefinition
import io.jnkscli.core.text.nullIfBlank
import io.jnkscli.core.text.trimmedOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
internal data class DefaultParamValueDto(
    @SerialName("_class")
    val clazz: String? = null,
    val value: JsonElement? = null,
)

@Serializable
internal data class ParameterDefinitionDto(
    @SerialName("_class")
    val clazz: String? = null,
    val name: String = "",
    val type: String? = null,
    val description: String? = null,
    val defaultParameterValue: DefaultParamValueDto? = null,
    val choices: List<String>? = null,
) {
    fun toDomain(): ParameterDefinition {
        val effectiveType = type ?: clazz?.substringAfterLast('.') ?: "Unknown"
        val isPassword =
            effectiveType.contains("Password", ignoreCase = true) ||
                defaultParameterValue?.clazz?.contains("Password", ignoreCase = true) == true
        val defaultVal = if (isPassword) null else defaultParameterValue?.value.toScalarStringOrNull()
        return ParameterDefinition(
            name = name,
            type = effectiveType,
            description = description.nullIfBlank(),
            defaultValue = defaultVal,
            choices = choices.orEmpty(),
            isPassword = isPassword,
        )
    }
}

@Serializable
internal data class BranchHeadTargetDto(
    val name: String? = null,
)

@Serializable
internal data class BranchHeadOriginDto(
    @SerialName("_class")
    val clazz: String? = null,
)

@Serializable
internal data class BranchHeadDto(
    @SerialName("_class")
    val clazz: String? = null,
    val id: String? = null,
    val originName: String? = null,
    val sourceBranch: String? = null,
    val target: BranchHeadTargetDto? = null,
    val origin: BranchHeadOriginDto? = null,
)

@Serializable
internal data class BranchDescriptorDto(
    val head: BranchHeadDto? = null,
)

@Serializable
internal data class JobPropertyDto(
    @SerialName("_class")
    val clazz: String? = null,
    val parameterDefinitions: List<ParameterDefinitionDto>? = null,
    val branch: BranchDescriptorDto? = null,
)

@Serializable
internal data class JobDetailsDto(
    @SerialName("_class")
    val clazz: String? = null,
    val name: String = "",
    val fullName: String? = null,
    val displayName: String? = null,
    val url: String? = null,
    val property: List<JobPropertyDto> = emptyList(),
    val actions: List<ActionDto> = emptyList(),
    val jobs: List<JobDetailsDto> = emptyList(),
    val builds: List<WorkflowRunDto> = emptyList(),
) {
    fun extractChangeRequestInfo(
        decodedName: String,
        titleFallback: String?,
        allowNameFallback: Boolean = true,
    ): ChangeRequestInfo? {
        val resolvedTitle = actions.firstNotNullOfOrNull { it.objectDisplayName.nullIfBlank() } ?: titleFallback
        val resolvedUrl = actions.firstNotNullOfOrNull { it.objectUrl.nullIfBlank() }
        val head = property.firstNotNullOfOrNull { it.branch?.head }

        if (head != null) {
            return extractFromBranchHead(head, decodedName, resolvedTitle, resolvedUrl)
        }
        if (allowNameFallback && CHANGE_REQUEST_NAME_REGEX.matches(decodedName)) {
            return ChangeRequestInfo(
                id = decodedName,
                sourceBranch = null,
                targetBranch = null,
                title = resolvedTitle,
                url = resolvedUrl,
                isFork = false,
            )
        }
        return null
    }

    private fun extractFromBranchHead(
        head: BranchHeadDto,
        decodedName: String,
        resolvedTitle: String?,
        resolvedUrl: String?,
    ): ChangeRequestInfo? {
        if (!isChangeRequestHeadClass(head.clazz)) {
            return null
        }
        val source = normalizeBranchRef(head.originName) ?: normalizeBranchRef(head.sourceBranch)
        val target = normalizeBranchRef(head.target?.name)
        val crId = head.id.trimmedOrNull() ?: decodedName
        // TRIGGER-04: fail closed when origin is absent or unknown; only explicit Default origin is same-repo.
        val originClass = head.origin?.clazz
        val isFork =
            originClass == null ||
                originClass.contains("Fork", ignoreCase = true) ||
                !originClass.contains("Default", ignoreCase = true)
        return ChangeRequestInfo(
            id = crId,
            sourceBranch = source,
            targetBranch = target,
            title = resolvedTitle,
            url = resolvedUrl,
            isFork = isFork,
        )
    }
}

private val CHANGE_REQUEST_NAME_REGEX = Regex("""^(PR|MR)-\d+$""")

private fun normalizeBranchRef(raw: String?): String? =
    raw?.trim()?.removePrefix("refs/heads/").nullIfBlank()

private fun isChangeRequestHeadClass(clazz: String?): Boolean {
    if (clazz == null) return false
    return clazz.contains("PullRequestSCMHead", ignoreCase = true) ||
        clazz.contains("MergeRequestSCMHead", ignoreCase = true) ||
        clazz.contains("ChangeRequestSCMHead", ignoreCase = true)
}

package io.jnkscli.jenkins

import io.jnkscli.core.model.ArtifactInfo
import io.jnkscli.core.model.BuildCause
import io.jnkscli.core.model.BuildParameter
import io.jnkscli.core.model.CauseKind
import io.jnkscli.core.model.RunId
import io.jnkscli.core.model.RunRef
import io.jnkscli.core.model.RunStatus
import io.jnkscli.core.model.RunSummary
import io.jnkscli.core.model.RuntimeJnksException
import io.jnkscli.core.model.WhoAmI
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
internal data class WhoAmIDto(
    val name: String = "",
    val authenticated: Boolean = false,
    val anonymous: Boolean = true,
    val authorities: List<String> = emptyList(),
) {
    fun toDomain(): WhoAmI =
        WhoAmI(
            name = name,
            authenticated = authenticated,
            anonymous = anonymous,
            authorities = authorities,
        )
}

@Serializable
internal data class ParameterValueDto(
    @SerialName("_class")
    val clazz: String? = null,
    val name: String = "",
    val value: JsonElement? = null,
) {
    fun toDomain(): BuildParameter {
        val isPassword = clazz?.contains("PasswordParameterValue", ignoreCase = true) == true
        val stringVal = if (isPassword) null else value.toScalarStringOrNull()
        return BuildParameter(
            name = name,
            value = stringVal,
            type = clazz?.substringAfterLast('.'),
            isPassword = isPassword,
        )
    }
}

@Serializable
internal data class CauseDto(
    @SerialName("_class")
    val clazz: String? = null,
    val shortDescription: String? = null,
    val userId: String? = null,
    val userName: String? = null,
    val upstreamProject: String? = null,
    val upstreamBuild: Int? = null,
    val upstreamUrl: String? = null,
) {
    fun toDomain(): BuildCause =
        BuildCause(
            kind = classifyCauseKind(),
            shortDescription = shortDescription,
            userId = userId,
            userName = userName,
            upstreamProject = upstreamProject,
            upstreamBuild = upstreamBuild,
            upstreamUrl = upstreamUrl,
        )

    private fun classifyCauseKind(): CauseKind =
        when {
            // Match both `Cause$UpstreamCause` and Pipeline's `BuildUpstreamCause`.
            upstreamProject != null && upstreamBuild != null -> CauseKind.UPSTREAM
            clazz?.contains("UpstreamCause") == true -> CauseKind.UPSTREAM
            userId != null || clazz?.contains("UserIdCause") == true -> CauseKind.USER
            clazz?.contains("ReplayCause") == true -> CauseKind.REPLAY
            isScmCauseClass(clazz) -> CauseKind.SCM
            else -> CauseKind.OTHER
        }

    companion object {
        private val SCM_CAUSE_MARKERS =
            listOf(
                "SCMTrigger",
                "BranchEventCause",
                "BranchIndexingCause",
                "GitLabWebHookCause",
                "GitHubPushCause",
            )

        private fun isScmCauseClass(clazz: String?): Boolean =
            clazz != null && SCM_CAUSE_MARKERS.any { marker -> clazz.contains(marker) }
    }
}

@Serializable
internal data class ActionDto(
    @SerialName("_class")
    val clazz: String? = null,
    val parameters: List<ParameterValueDto>? = null,
    val causes: List<CauseDto>? = null,
    val failCount: Int? = null,
    val skipCount: Int? = null,
    val totalCount: Int? = null,
    val urlName: String? = null,
    val objectDisplayName: String? = null,
    val objectUrl: String? = null,
)

@Serializable
internal data class CrumbDto(
    val crumbRequestField: String = "Jenkins-Crumb",
    val crumb: String = "",
)

@Serializable
internal data class ArtifactDto(
    val fileName: String = "",
    val displayPath: String = "",
    val relativePath: String = "",
) {
    fun toDomain(): ArtifactInfo =
        ArtifactInfo(
            fileName = fileName,
            displayPath = displayPath,
            relativePath = relativePath,
        )
}

@Serializable
internal data class WorkflowRunDto(
    val number: Int = 0,
    val queueId: Long? = null,
    val building: Boolean = false,
    val inProgress: Boolean? = null,
    val result: String? = null,
    val timestamp: Long? = null,
    val duration: Long? = null,
    val estimatedDuration: Long? = null,
    val url: String? = null,
    val fullDisplayName: String? = null,
    val actions: List<ActionDto> = emptyList(),
    val artifacts: List<ArtifactDto> = emptyList(),
) {
    fun extractCauses(): List<BuildCause> =
        actions.flatMap { it.causes.orEmpty() }.map(CauseDto::toDomain)

    fun extractParameters(): List<BuildParameter> =
        actions.flatMap { it.parameters.orEmpty() }.map(ParameterValueDto::toDomain)

    fun toRunSummary(
        profileName: String,
        jobDisplayName: String,
        child: String? = null,
        title: String? = null,
    ): RunSummary {
        if (number <= 0) {
            throw RuntimeJnksException(
                "Jenkins returned invalid build payload for '$jobDisplayName': missing positive build number (got $number)",
            )
        }
        val isRunning = building || (inProgress == true)
        val status = RunStatus.fromJenkins(building = isRunning, result = result)
        val runId =
            RunId(
                profile = null,
                job = jobDisplayName,
                child = child,
                ref = RunRef.BuildNumber(number),
            ).canonical()
        return RunSummary(
            profile = profileName,
            runId = runId,
            job = jobDisplayName,
            child = child,
            title = title,
            number = number,
            queueId = queueId,
            status = status,
            url = url,
            timestampMillis = timestamp,
            durationMillis = duration,
            estimatedDurationMillis = estimatedDuration,
            causes = extractCauses(),
        )
    }
}

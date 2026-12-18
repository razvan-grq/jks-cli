package io.jkscli.jenkins

import io.jkscli.core.model.ArtifactInfo
import io.jkscli.core.model.BuildCause
import io.jkscli.core.model.BuildParameter
import io.jkscli.core.model.CauseKind
import io.jkscli.core.model.ChangeRequestInfo
import io.jkscli.core.model.ParameterDefinition
import io.jkscli.core.model.QueueItem
import io.jkscli.core.model.RunId
import io.jkscli.core.model.RunRef
import io.jkscli.core.model.RunStatus
import io.jkscli.core.model.RunSummary
import io.jkscli.core.model.StageSummary
import io.jkscli.core.model.TestReportSummary
import io.jkscli.core.model.TestSuiteSummary
import io.jkscli.core.model.WhoAmI
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

internal val jenkinsJson =
    Json {
        ignoreUnknownKeys = true
        isLenient = true
        explicitNulls = false
    }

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
        val stringVal =
            if (isPassword) {
                null
            } else {
                value.toScalarStringOrNull()
            }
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
    fun toDomain(): BuildCause {
        val kind =
            when {
                // Phase 0 #3: match both `Cause$UpstreamCause` and Pipeline's `BuildUpstreamCause`
                upstreamProject != null && upstreamBuild != null -> CauseKind.UPSTREAM
                clazz?.contains("UpstreamCause") == true -> CauseKind.UPSTREAM
                userId != null || clazz?.contains("UserIdCause") == true -> CauseKind.USER
                clazz?.contains("ReplayCause") == true -> CauseKind.REPLAY
                clazz?.contains("SCMTrigger") == true ||
                    clazz?.contains("BranchEventCause") == true ||
                    clazz?.contains("BranchIndexingCause") == true ||
                    clazz?.contains("GitLabWebHookCause") == true ||
                    clazz?.contains("GitHubPushCause") == true -> CauseKind.SCM
                else -> CauseKind.OTHER
            }
        return BuildCause(
            kind = kind,
            shortDescription = shortDescription,
            userId = userId,
            userName = userName,
            upstreamProject = upstreamProject,
            upstreamBuild = upstreamBuild,
            upstreamUrl = upstreamUrl,
        )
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
        actions.flatMap { it.causes.orEmpty() }.map { it.toDomain() }

    fun extractParameters(): List<BuildParameter> =
        actions.flatMap { it.parameters.orEmpty() }.map { it.toDomain() }

    fun toRunSummary(
        profileName: String,
        jobDisplayName: String,
        child: String? = null,
        title: String? = null,
    ): RunSummary {
        if (number <= 0) {
            throw io.jkscli.core.model.RuntimeJksException(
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

@Serializable
internal data class QueueTaskDto(
    val name: String? = null,
    val url: String? = null,
)

@Serializable
internal data class QueueExecutableDto(
    val number: Int? = null,
    val url: String? = null,
)

@Serializable
internal data class QueueItemDto(
    @SerialName("_class")
    val clazz: String? = null,
    val id: Long = 0L,
    val why: String? = null,
    val blocked: Boolean = false,
    val buildable: Boolean = false,
    val stuck: Boolean = false,
    val cancelled: Boolean = false,
    val inQueueSince: Long? = null,
    val task: QueueTaskDto? = null,
    val executable: QueueExecutableDto? = null,
    val actions: List<ActionDto> = emptyList(),
) {
    fun toDomain(): QueueItem =
        QueueItem(
            id = id,
            jobName = task?.name,
            jobUrl = task?.url,
            why = why,
            blocked = blocked,
            buildable = buildable,
            stuck = stuck,
            cancelled = cancelled,
            inQueueSinceMillis = inQueueSince,
            executableNumber = executable?.number,
            executableUrl = executable?.url,
            causes = actions.flatMap { it.causes.orEmpty() }.map { it.toDomain() },
            parameters = actions.flatMap { it.parameters.orEmpty() }.map { it.toDomain() },
        )
}

@Serializable
internal data class QueueListDto(
    val items: List<QueueItemDto> = emptyList(),
)

@Serializable
internal data class WfApiStageDto(
    val id: String = "",
    val name: String = "",
    val status: String = "",
    val startTimeMillis: Long = 0L,
    val durationMillis: Long = 0L,
    val pauseDurationMillis: Long = 0L,
) {
    fun toDomain(): StageSummary =
        StageSummary(
            id = id,
            name = name,
            status = status,
            startTimeMillis = startTimeMillis,
            durationMillis = durationMillis,
            pauseDurationMillis = pauseDurationMillis,
            nodeWaitMillis = null,
        )
}

@Serializable
internal data class WfApiDescribeDto(
    val id: String = "",
    val name: String = "",
    val status: String = "",
    val startTimeMillis: Long = 0L,
    val endTimeMillis: Long = 0L,
    val durationMillis: Long = 0L,
    val queueDurationMillis: Long = 0L,
    val pauseDurationMillis: Long = 0L,
    val stages: List<WfApiStageDto> = emptyList(),
)

@Serializable
internal data class TestCaseDto(
    val status: String = "",
    val skipped: Boolean = false,
)

@Serializable
internal data class TestSuiteDto(
    val name: String = "",
    val duration: Double = 0.0,
    val cases: List<TestCaseDto> = emptyList(),
) {
    fun toDomain(): TestSuiteSummary {
        var passed = 0
        var failed = 0
        var skipped = 0
        for (c in cases) {
            when {
                c.skipped || c.status.equals("SKIPPED", ignoreCase = true) -> skipped++
                c.status.equals("PASSED", ignoreCase = true) ||
                    c.status.equals("FIXED", ignoreCase = true) -> passed++
                else -> failed++
            }
        }
        return TestSuiteSummary(
            name = name,
            durationSeconds = duration,
            passCount = passed,
            failCount = failed,
            skipCount = skipped,
        )
    }
}

@Serializable
internal data class TestReportDto(
    val passCount: Int = 0,
    val failCount: Int = 0,
    val skipCount: Int = 0,
    val duration: Double = 0.0,
    val suites: List<TestSuiteDto> = emptyList(),
) {
    fun toDomain(): TestReportSummary =
        TestReportSummary(
            passCount = passCount,
            failCount = failCount,
            skipCount = skipCount,
            totalCount = passCount + failCount + skipCount,
            durationSeconds = duration,
            suites = suites.map { it.toDomain() },
        )
}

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
        val defaultVal =
            if (isPassword) {
                null
            } else {
                defaultParameterValue?.value.toScalarStringOrNull()
            }
        return ParameterDefinition(
            name = name,
            type = effectiveType,
            description = description?.takeIf { it.isNotBlank() },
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
        val resolvedTitle =
            actions.firstNotNullOfOrNull { it.objectDisplayName?.takeIf { s -> s.isNotBlank() } } ?: titleFallback
        val resolvedUrl = actions.firstNotNullOfOrNull { it.objectUrl?.takeIf { s -> s.isNotBlank() } }
        val head = property.firstNotNullOfOrNull { it.branch?.head }

        if (head != null) {
            if (!isChangeRequestHeadClass(head.clazz)) {
                return null
            }
            val source = normalizeBranchRef(head.originName) ?: normalizeBranchRef(head.sourceBranch)
            val target = normalizeBranchRef(head.target?.name)
            val crId = head.id?.trim()?.takeIf { it.isNotEmpty() } ?: decodedName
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
}

private val CHANGE_REQUEST_NAME_REGEX = Regex("""^(PR|MR)-\d+$""")

private fun normalizeBranchRef(raw: String?): String? =
    raw?.trim()?.removePrefix("refs/heads/")?.takeIf { it.isNotEmpty() }

private fun isChangeRequestHeadClass(clazz: String?): Boolean {
    if (clazz == null) return false
    return clazz.contains("PullRequestSCMHead", ignoreCase = true) ||
        clazz.contains("MergeRequestSCMHead", ignoreCase = true) ||
        clazz.contains("ChangeRequestSCMHead", ignoreCase = true)
}

private fun JsonElement?.toScalarStringOrNull(): String? =
    when (this) {
        null, is JsonNull -> null
        is JsonPrimitive -> content
        else -> toString()
    }

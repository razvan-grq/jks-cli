package io.jnkscli.jenkins

import io.jnkscli.core.model.JenkinsPathEncoder
import io.jnkscli.core.model.NotFoundException
import io.jnkscli.core.model.ParameterDefinition
import io.jnkscli.core.model.QueueItem
import io.jnkscli.core.model.RunSummary
import io.jnkscli.core.model.RuntimeJnksException
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.WhoAmI
import io.jnkscli.core.text.PercentCodec
import io.jnkscli.core.text.nullIfBlank

/**
 * Implements read-only Jenkins metadata, job tree, queue, stage, and test-report queries
 * (`COMMANDS-02`, `NAMING-02`, `TRIGGER-01`, `TRIGGER-04`).
 */
@Spec("COMMANDS-02", "NAMING-02", "TRIGGER-01", "TRIGGER-04")
internal class JenkinsQueryService(
    private val transport: JenkinsHttpTransport,
) : JenkinsQueryApi {
    override suspend fun whoAmI(): WhoAmI {
        val text = transport.getText("/whoAmI/api/json")
        return decodeJenkinsJson<WhoAmIDto>(text, "/whoAmI/api/json").toDomain()
    }

    override suspend fun getRun(
        jenkinsJobPath: String,
        child: String?,
        buildNumber: Int,
        profileName: String,
        jobDisplayName: String,
    ): RunDetails {
        val path = "/${JenkinsPathEncoder.buildPath(jenkinsJobPath, child, buildNumber)}/api/json"
        val raw = transport.getText(path)
        val dto = decodeJenkinsJson<WorkflowRunDto>(raw, path)
        return RunDetails(
            summary = dto.toRunSummary(profileName = profileName, jobDisplayName = jobDisplayName, child = child),
            parameters = dto.extractParameters(),
            artifacts = dto.artifacts.map(ArtifactDto::toDomain),
            rawJson = raw,
        )
    }

    override suspend fun getQueueItem(queueId: Long): QueueItem {
        val path = "/${JenkinsPathEncoder.queueItemPath(queueId)}/api/json"
        val raw =
            try {
                transport.getText(path)
            } catch (e: NotFoundException) {
                throw NotFoundException(
                    "Queue item #$queueId not found (HTTP 404). Jenkins forgets completed/cancelled queue items " +
                        "after a short retention window — run 'jnks run list' to find the assigned build number.",
                    e,
                )
            }
        return decodeJenkinsJson<QueueItemDto>(raw, path).toDomain()
    }

    override suspend fun getQueueItems(): List<QueueItem> {
        val query = mapOf("tree" to QUEUE_LIST_TREE)
        val raw = transport.getText("/queue/api/json", query)
        return decodeJenkinsJson<QueueListDto>(raw, "/queue/api/json").items.map(QueueItemDto::toDomain)
    }

    override suspend fun getJobParameterDefinitions(
        jenkinsJobPath: String,
        child: String?,
    ): List<ParameterDefinition> {
        val path = "/${JenkinsPathEncoder.jobPath(jenkinsJobPath, child)}/api/json"
        val query = mapOf("tree" to JOB_PARAMS_TREE)
        val raw = transport.getText(path, query)
        val dto = decodeJenkinsJson<JobDetailsDto>(raw, path)
        return dto.property.flatMap { it.parameterDefinitions.orEmpty() }.map(ParameterDefinitionDto::toDomain)
    }

    override suspend fun getJobDetails(
        jenkinsJobPath: String,
        child: String?,
    ): JobInspection {
        val path = "/${JenkinsPathEncoder.jobPath(jenkinsJobPath, child)}/api/json"
        val query = mapOf("tree" to JOB_DETAILS_TREE)
        val raw = transport.getText(path, query)
        val dto = decodeJenkinsJson<JobDetailsDto>(raw, path)
        return toJobInspection(dto, jenkinsJobPath, child)
    }

    override suspend fun listJobRuns(
        jenkinsJobPath: String,
        child: String?,
        limit: Int,
        profileName: String,
        jobDisplayName: String,
    ): List<RunSummary> {
        val safeLimit = limit.coerceAtLeast(1)
        val path = "/${JenkinsPathEncoder.jobPath(jenkinsJobPath, child)}/api/json"
        val query = mapOf("tree" to "name,fullName,url,$BUILD_SUMMARY_FIELDS{0,$safeLimit}")
        val raw = transport.getText(path, query)
        val dto = decodeJenkinsJson<JobDetailsDto>(raw, path)
        return dto.builds.map { it.toRunSummary(profileName = profileName, jobDisplayName = jobDisplayName, child = child) }
    }

    override suspend fun getJobTree(
        jenkinsPath: String,
        buildsPerJob: Int,
        profileName: String,
        jobAliasResolver: (String) -> String,
    ): JobTreeItem {
        val safeLimit = buildsPerJob.coerceAtLeast(1)
        val path = "/${JenkinsPathEncoder.jobPath(jenkinsPath)}/api/json"
        val buildTree = "$BUILD_SUMMARY_FIELDS{0,$safeLimit}"
        val query =
            mapOf(
                "tree" to
                    "_class,name,fullName,displayName,url,$buildTree," +
                    "jobs[_class,name,fullName,displayName,url," +
                    "property[branch[head[$HEAD_FIELDS]]]," +
                    "actions[_class,objectDisplayName,objectUrl],$buildTree]",
            )
        val raw = transport.getText(path, query)
        val dto = decodeJenkinsJson<JobDetailsDto>(raw, path)
        return mapJobTreeItem(
            dto = dto,
            parentPath = null,
            parentIsMultibranch = false,
            profileName = profileName,
            jobAliasResolver = jobAliasResolver,
        )
    }

    override suspend fun getWfApiDescribe(
        jenkinsJobPath: String,
        child: String?,
        buildNumber: Int,
    ): WfApiResult? {
        val path = "/${JenkinsPathEncoder.buildPath(jenkinsJobPath, child, buildNumber)}/wfapi/describe"
        val raw = transport.getTextOrNullOn404(path) ?: return null
        val dto = decodeJenkinsJson<WfApiDescribeDto>(raw, path)
        return WfApiResult(
            stages = dto.stages.map(WfApiStageDto::toDomain),
            rawJson = raw,
        )
    }

    override suspend fun getTimestampedConsole(
        jenkinsJobPath: String,
        child: String?,
        buildNumber: Int,
    ): String? {
        val path = "/${JenkinsPathEncoder.buildPath(jenkinsJobPath, child, buildNumber)}/timestamps/"
        val query =
            mapOf(
                "time" to "yyyy-MM-dd'T'HH:mm:ss.SSSX",
                "appendLog" to "",
            )
        return try {
            transport.getTextOrNullOn404(path, query)
        } catch (_: RuntimeJnksException) {
            null
        }
    }

    override suspend fun getTestReport(
        jenkinsJobPath: String,
        child: String?,
        buildNumber: Int,
    ): TestReportResult? {
        val path = "/${JenkinsPathEncoder.buildPath(jenkinsJobPath, child, buildNumber)}/testReport/api/json"
        val raw = transport.getTextOrNullOn404(path) ?: return null
        val dto = decodeJenkinsJson<TestReportDto>(raw, path)
        return TestReportResult(
            summary = dto.toDomain(),
            rawJson = raw,
        )
    }

    private fun toJobInspection(
        dto: JobDetailsDto,
        jenkinsJobPath: String,
        child: String?,
    ): JobInspection {
        val decodedSelf = PercentCodec.decodePreservingPlus(dto.name)
        val selfTitle = distinctTitle(dto.displayName, decodedSelf)
        val isMultibranch = dto.clazz?.contains("MultiBranch", ignoreCase = true) == true
        val isFolder = !isMultibranch && dto.clazz?.contains("Folder", ignoreCase = true) == true
        val hasBranchProperty =
            dto.property.any {
                it.branch != null || it.clazz?.contains("BranchJobProperty", ignoreCase = true) == true
            }
        val children = dto.jobs.map { childDto -> toChildSummary(childDto, isMultibranch) }
        return JobInspection(
            fullName = dto.fullName ?: jenkinsJobPath,
            name = dto.name,
            displayName = dto.displayName,
            url = dto.url,
            isMultibranch = isMultibranch,
            isFolder = isFolder,
            hasBranchProperty = hasBranchProperty,
            parameterDefinitions = dto.property.flatMap { it.parameterDefinitions.orEmpty() }.map(ParameterDefinitionDto::toDomain),
            children = children,
            changeRequest = dto.extractChangeRequestInfo(decodedSelf, selfTitle, allowNameFallback = child != null || hasBranchProperty),
        )
    }

    private fun toChildSummary(
        childDto: JobDetailsDto,
        parentIsMultibranch: Boolean,
    ): JobChildSummary {
        val decoded = PercentCodec.decodePreservingPlus(childDto.name)
        val title = distinctTitle(childDto.displayName, decoded)
        return JobChildSummary(
            name = childDto.name,
            decodedName = decoded,
            displayName = childDto.displayName,
            title = title,
            url = childDto.url,
            changeRequest = childDto.extractChangeRequestInfo(decoded, title, allowNameFallback = parentIsMultibranch),
        )
    }

    private fun mapJobTreeItem(
        dto: JobDetailsDto,
        parentPath: String?,
        parentIsMultibranch: Boolean,
        profileName: String,
        jobAliasResolver: (String) -> String,
    ): JobTreeItem {
        val fullName = resolveFullName(dto, parentPath)
        val selfIsMultibranch = dto.clazz?.contains("MultiBranch", ignoreCase = true) == true
        val decodedName = PercentCodec.decodePreservingPlus(dto.name)
        val isMultibranchChild = parentIsMultibranch && parentPath != null
        val displayJob = jobAliasResolver(if (isMultibranchChild) parentPath else fullName)
        // COMMANDS-02: canonical child uses PercentCodec.decodePreservingPlus(name), never displayName;
        // when displayName differs (e.g. PR/MR titles), carry it separately as `title`.
        val childName = decodedName.takeIf { isMultibranchChild }
        val title = distinctTitle(dto.displayName, decodedName).takeIf { isMultibranchChild }
        val changeRequest =
            if (isMultibranchChild) {
                dto.extractChangeRequestInfo(decodedName, title, allowNameFallback = true)
            } else {
                null
            }

        return JobTreeItem(
            fullName = fullName,
            name = dto.name,
            displayName = dto.displayName,
            url = dto.url,
            clazz = dto.clazz,
            decodedName = decodedName,
            title = title,
            changeRequest = changeRequest,
            builds =
                dto.builds.map {
                    it.toRunSummary(
                        profileName = profileName,
                        jobDisplayName = displayJob,
                        child = childName,
                        title = title,
                    )
                },
            children =
                dto.jobs.map { childDto ->
                    mapJobTreeItem(
                        dto = childDto,
                        parentPath = fullName,
                        parentIsMultibranch = selfIsMultibranch,
                        profileName = profileName,
                        jobAliasResolver = jobAliasResolver,
                    )
                },
        )
    }

    private fun resolveFullName(
        dto: JobDetailsDto,
        parentPath: String?,
    ): String = dto.fullName ?: if (parentPath != null) "$parentPath/${dto.name}" else dto.name

    private fun distinctTitle(
        displayName: String?,
        decodedName: String,
    ): String? = displayName.nullIfBlank()?.takeIf { it != decodedName }

    companion object {
        private const val HEAD_FIELDS = "_class,id,originName,sourceBranch,target[name],origin[_class]"
        private const val PARAM_FIELDS = "_class,name,type,description,choices,defaultParameterValue[_class,value]"
        private const val BUILD_SUMMARY_FIELDS =
            "builds[number,queueId,building,inProgress,result,timestamp,duration,estimatedDuration,url," +
                "actions[causes[userId,userName,shortDescription,upstreamProject,upstreamBuild,upstreamUrl]]]"
        private const val QUEUE_LIST_TREE =
            "items[id,why,blocked,buildable,stuck,cancelled,inQueueSince,task[name,url]," +
                "executable[number,url],actions[causes[userId,userName,shortDescription,upstreamProject,upstreamBuild,upstreamUrl]," +
                "parameters[name,value]]]"
        private const val JOB_PARAMS_TREE = "name,fullName,property[parameterDefinitions[$PARAM_FIELDS]]"
        private const val JOB_DETAILS_TREE =
            "_class,name,fullName,displayName,url," +
                "property[_class,parameterDefinitions[$PARAM_FIELDS],branch[head[$HEAD_FIELDS]]]," +
                "actions[_class,objectDisplayName,objectUrl]," +
                "jobs[name,fullName,displayName,url,property[_class,branch[head[$HEAD_FIELDS]]],actions[_class,objectDisplayName,objectUrl]]"
    }
}

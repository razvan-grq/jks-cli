package io.jkscli.jenkins

import io.jkscli.core.io.AtomicFileWriter
import io.jkscli.core.model.ArtifactInfo
import io.jkscli.core.model.AuthException
import io.jkscli.core.model.BuildParameter
import io.jkscli.core.model.CauseKind
import io.jkscli.core.model.ChangeRequestInfo
import io.jkscli.core.model.DownstreamRunRef
import io.jkscli.core.model.ForbiddenException
import io.jkscli.core.model.JenkinsPathEncoder
import io.jkscli.core.model.JksException
import io.jkscli.core.model.NotFoundException
import io.jkscli.core.model.Origin
import io.jkscli.core.model.ParameterDefinition
import io.jkscli.core.model.QueueItem
import io.jkscli.core.model.RunSummary
import io.jkscli.core.model.RuntimeJksException
import io.jkscli.core.model.Spec
import io.jkscli.core.model.StageSummary
import io.jkscli.core.model.TestReportSummary
import io.jkscli.core.model.TriggerResult
import io.jkscli.core.model.UsageException
import io.jkscli.core.model.WhoAmI
import io.jkscli.core.text.AsciiTables
import io.jkscli.core.text.PathNormalizer
import io.jkscli.core.text.PercentCodec
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.java.Java
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerializationException
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.time.Duration
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds

data class JenkinsConnectionConfig(
    val baseUrl: String,
    val user: String,
    val token: String,
    val tlsTrustPemPath: Path? = null,
    val allowInsecureLocalhost: Boolean = false,
    val requestTimeoutMillis: Long = DEFAULT_REQUEST_TIMEOUT_MILLIS,
    val idleTimeoutMillis: Long = DEFAULT_IDLE_TIMEOUT_MILLIS,
) {
    val normalizedBaseUrl: String = Origin.normalizeBaseUrl(baseUrl)
    val origin: Origin = Origin.parse(normalizedBaseUrl)
    val contextPathPrefix: String =
        URI(normalizedBaseUrl).rawPath?.trimEnd('/').orEmpty()

    override fun toString(): String =
        "JenkinsConnectionConfig(baseUrl=$normalizedBaseUrl, user=$user, token=<redacted>)"

    companion object {
        const val DEFAULT_REQUEST_TIMEOUT_MILLIS: Long = 30_000L
        const val DEFAULT_IDLE_TIMEOUT_MILLIS: Long = 30_000L
    }
}

data class RunDetails(
    val summary: RunSummary,
    val parameters: List<BuildParameter>,
    val artifacts: List<ArtifactInfo>,
    val rawJson: String,
)

data class WfApiResult(
    val stages: List<StageSummary>,
    val rawJson: String,
)

data class TestReportResult(
    val summary: TestReportSummary,
    val rawJson: String,
)

data class JobTreeItem(
    val fullName: String,
    val name: String,
    val displayName: String?,
    val url: String?,
    val builds: List<RunSummary>,
    val children: List<JobTreeItem> = emptyList(),
    val clazz: String? = null,
    val decodedName: String = name,
    val title: String? = null,
    val changeRequest: ChangeRequestInfo? = null,
)

data class JobChildSummary(
    val name: String,
    val decodedName: String,
    val displayName: String?,
    val title: String?,
    val url: String?,
    val changeRequest: ChangeRequestInfo? = null,
)

/**
 * Thrown when Jenkins accepted a build trigger (HTTP 201 or 303) but its `Location` header
 * was missing or failed bound-origin / anchored-path validation (`TRIGGER-05`).
 * The `Location` URL is NEVER followed or requested.
 */
@Spec("TRIGGER-05")
class TriggerAcceptedLocationException(
    message: String,
    val extractedQueueId: Long? = null,
    cause: Throwable? = null,
) : RuntimeJksException(message, cause)

data class JobInspection(
    val fullName: String,
    val name: String,
    val displayName: String?,
    val url: String?,
    val isMultibranch: Boolean,
    val isFolder: Boolean = false,
    val hasBranchProperty: Boolean = false,
    val parameterDefinitions: List<ParameterDefinition> = emptyList(),
    val children: List<JobChildSummary> = emptyList(),
    val changeRequest: ChangeRequestInfo? = null,
)

data class RawApiResponse(
    val statusCode: Int,
    val contentType: String?,
    val body: String,
)

data class RawApiBytesResponse(
    val statusCode: Int,
    val contentType: String?,
    val bytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RawApiBytesResponse) return false
        return statusCode == other.statusCode &&
            contentType == other.contentType &&
            bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = statusCode
        result = 31 * result + (contentType?.hashCode() ?: 0)
        result = 31 * result + bytes.contentHashCode()
        return result
    }
}

data class RawApiStreamResult(
    val statusCode: Int,
    val contentType: String?,
    val bytesWritten: Long,
)

/**
 * Ktor-based read-only (`0.1`) Jenkins HTTP client enforcing `AUTH-02`, `AUTH-03`, `API-01`, `API-03`, and `IO-01`:
 * - Basic auth (`user:token`) sent ONLY to [config.origin] over HTTPS (or loopback-only HTTP when enabled).
 * - Manual redirect loop (max 5 hops): once a chain leaves [config.origin], credentials are NEVER
 *   re-attached even if a later hop redirects back; same-origin redirects must pass [ApiPathPolicy].
 * - Total per-request timeout so stalled servers never hang `run watch` indefinitely (`API-03`).
 * - Raw byte endpoints for byte-for-byte fidelity (`consoleText`, `jks api`, `IO-01`).
 */
@Spec("AUTH-02", "AUTH-03", "API-01", "API-03", "IO-01", "NAMING-02", "COMMANDS-02", "TRIGGER-01", "TRIGGER-03", "TRIGGER-04", "TRIGGER-05")
class JenkinsClient private constructor(
    val config: JenkinsConnectionConfig,
    private val hostResolver: HostResolver,
    private val httpClient: HttpClient,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : AutoCloseable by httpClient {
    constructor(config: JenkinsConnectionConfig) : this(
        config = config,
        hostResolver = SystemHostResolver,
        httpClient = createHttpClient(config, null),
    )

    constructor(
        config: JenkinsConnectionConfig,
        engine: HttpClientEngine? = null,
        hostResolver: HostResolver = SystemHostResolver,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(
        config = config,
        hostResolver = hostResolver,
        httpClient = createHttpClient(config, engine),
        ioDispatcher = ioDispatcher,
    )

    private val basicAuthHeader: String =
        "Basic " +
            Base64.getEncoder()
                .encodeToString("${config.user}:${config.token}".toByteArray(StandardCharsets.UTF_8))

    suspend fun whoAmI(): WhoAmI {
        val text = getText("/whoAmI/api/json")
        return decodeJson<WhoAmIDto>(text, "/whoAmI/api/json").toDomain()
    }

    suspend fun getRun(
        jenkinsJobPath: String,
        child: String? = null,
        buildNumber: Int,
        profileName: String,
        jobDisplayName: String = jenkinsJobPath,
    ): RunDetails {
        val path = "/${JenkinsPathEncoder.buildPath(jenkinsJobPath, child, buildNumber)}/api/json"
        val raw = getText(path)
        val dto = decodeJson<WorkflowRunDto>(raw, path)
        return RunDetails(
            summary = dto.toRunSummary(profileName = profileName, jobDisplayName = jobDisplayName, child = child),
            parameters = dto.extractParameters(),
            artifacts = dto.artifacts.map { it.toDomain() },
            rawJson = raw,
        )
    }

    suspend fun getQueueItem(queueId: Long): QueueItem {
        val path = "/${JenkinsPathEncoder.queueItemPath(queueId)}/api/json"
        val raw =
            try {
                getText(path)
            } catch (e: NotFoundException) {
                throw NotFoundException(
                    "Queue item #$queueId not found (HTTP 404). Jenkins forgets completed/cancelled queue items " +
                        "after a short retention window — run 'jks run list' to find the assigned build number.",
                    e,
                )
            }
        return decodeJson<QueueItemDto>(raw, path).toDomain()
    }

    suspend fun getQueueItems(): List<QueueItem> {
        val query =
            mapOf(
                "tree" to
                    "items[id,why,blocked,buildable,stuck,cancelled,inQueueSince,task[name,url]," +
                    "executable[number,url],actions[causes[userId,userName,shortDescription,upstreamProject,upstreamBuild,upstreamUrl]," +
                    "parameters[name,value]]]",
            )
        val raw = getText("/queue/api/json", query)
        return decodeJson<QueueListDto>(raw, "/queue/api/json").items.map { it.toDomain() }
    }

    suspend fun getJobParameterDefinitions(
        jenkinsJobPath: String,
        child: String? = null,
    ): List<ParameterDefinition> {
        val path = "/${JenkinsPathEncoder.jobPath(jenkinsJobPath, child)}/api/json"
        val query =
            mapOf(
                "tree" to "name,fullName,property[parameterDefinitions[_class,name,type,description,choices,defaultParameterValue[_class,value]]]",
            )
        val raw = getText(path, query)
        val dto = decodeJson<JobDetailsDto>(raw, path)
        return dto.property.flatMap { it.parameterDefinitions.orEmpty() }.map { it.toDomain() }
    }

    /**
     * Inspects a Jenkins job (or multibranch child) including `parameterDefinitions` and Branch Source
     * MR/PR metadata (`TRIGGER-01`, `TRIGGER-03`, `TRIGGER-04`, `COMMANDS-02`).
     */
    suspend fun getJobDetails(
        jenkinsJobPath: String,
        child: String? = null,
    ): JobInspection {
        val path = "/${JenkinsPathEncoder.jobPath(jenkinsJobPath, child)}/api/json"
        val headFields = "_class,id,originName,sourceBranch,target[name],origin[_class]"
        val paramFields = "_class,name,type,description,choices,defaultParameterValue[_class,value]"
        val branchMeta = "property[_class,parameterDefinitions[$paramFields],branch[head[$headFields]]],actions[_class,objectDisplayName,objectUrl]"
        val childTree = "jobs[name,fullName,displayName,url,property[_class,branch[head[$headFields]]],actions[_class,objectDisplayName,objectUrl]]"
        val query = mapOf("tree" to "_class,name,fullName,displayName,url,$branchMeta,$childTree")
        val raw = getText(path, query)
        val dto = decodeJson<JobDetailsDto>(raw, path)
        val decodedSelf = PercentCodec.decodePreservingPlus(dto.name)
        val selfTitle = dto.displayName?.takeIf { it.isNotBlank() && it != decodedSelf }
        val isMultibranch = dto.clazz?.contains("MultiBranch", ignoreCase = true) == true
        val isFolder = !isMultibranch && dto.clazz?.contains("Folder", ignoreCase = true) == true
        val hasBranchProperty =
            dto.property.any {
                it.branch != null || it.clazz?.contains("BranchJobProperty", ignoreCase = true) == true
            }
        val children =
            dto.jobs.map { childDto ->
                val decoded = PercentCodec.decodePreservingPlus(childDto.name)
                val title = childDto.displayName?.takeIf { it.isNotBlank() && it != decoded }
                JobChildSummary(
                    name = childDto.name,
                    decodedName = decoded,
                    displayName = childDto.displayName,
                    title = title,
                    url = childDto.url,
                    changeRequest = childDto.extractChangeRequestInfo(decoded, title, allowNameFallback = isMultibranch),
                )
            }
        return JobInspection(
            fullName = dto.fullName ?: jenkinsJobPath,
            name = dto.name,
            displayName = dto.displayName,
            url = dto.url,
            isMultibranch = isMultibranch,
            isFolder = isFolder,
            hasBranchProperty = hasBranchProperty,
            parameterDefinitions = dto.property.flatMap { it.parameterDefinitions.orEmpty() }.map { it.toDomain() },
            children = children,
            changeRequest = dto.extractChangeRequestInfo(decodedSelf, selfTitle, allowNameFallback = child != null || hasBranchProperty),
        )
    }

    /**
     * Triggers a Jenkins build (`TRIGGER-03`, `TRIGGER-05`):
     * - Uses `POST /buildWithParameters` when [hasParameterDefinitions] is true and `POST /build` when false.
     * - Enforces `AUTH-02` transport policy and NEVER follows HTTP redirects on `POST`.
     * - Retries once with a validated CSRF crumb (`/crumbIssuer/api/json` on bound origin only) if Jenkins returns HTTP 403 mentioning crumb.
     */
    suspend fun triggerBuild(
        jenkinsJobPath: String,
        child: String? = null,
        params: Map<String, String> = emptyMap(),
        hasParameterDefinitions: Boolean,
    ): TriggerResult {
        if (!hasParameterDefinitions && params.isNotEmpty()) {
            throw UsageException("Cannot pass build parameters to an unparameterized job '$jenkinsJobPath'")
        }
        val endpoint = if (hasParameterDefinitions) "buildWithParameters" else "build"
        val path = "/${JenkinsPathEncoder.jobPath(jenkinsJobPath, child)}/$endpoint"
        val url = buildUrl(path, emptyMap())
        val formBody =
            if (hasParameterDefinitions && params.isNotEmpty()) {
                encodeFormParams(params)
            } else {
                ""
            }

        var response = executePostSingleHop(url, formBody, crumb = null)
        if (response.statusCode == 403 && response.body.contains("crumb", ignoreCase = true)) {
            val crumb = fetchCrumbOrNull()
            if (crumb != null) {
                response = executePostSingleHop(url, formBody, crumb = crumb)
            }
        }
        return parseTriggerResponse(response, url)
    }

    suspend fun listJobRuns(
        jenkinsJobPath: String,
        child: String? = null,
        limit: Int = 20,
        profileName: String,
        jobDisplayName: String = jenkinsJobPath,
    ): List<RunSummary> {
        val safeLimit = limit.coerceAtLeast(1)
        val path = "/${JenkinsPathEncoder.jobPath(jenkinsJobPath, child)}/api/json"
        val query =
            mapOf(
                "tree" to
                    "name,fullName,url,builds[number,queueId,building,inProgress,result,timestamp,duration," +
                    "estimatedDuration,url,actions[causes[userId,userName,shortDescription,upstreamProject,upstreamBuild,upstreamUrl]]]{0,$safeLimit}",
            )
        val raw = getText(path, query)
        val dto = decodeJson<JobDetailsDto>(raw, path)
        return dto.builds.map { it.toRunSummary(profileName = profileName, jobDisplayName = jobDisplayName, child = child) }
    }

    suspend fun getJobTree(
        jenkinsPath: String,
        buildsPerJob: Int = 10,
        profileName: String,
        jobAliasResolver: (String) -> String = { it },
    ): JobTreeItem {
        val safeLimit = buildsPerJob.coerceAtLeast(1)
        val path = "/${JenkinsPathEncoder.jobPath(jenkinsPath)}/api/json"
        val buildTree =
            "builds[number,queueId,building,inProgress,result,timestamp,duration,estimatedDuration,url," +
                "actions[causes[userId,userName,shortDescription,upstreamProject,upstreamBuild,upstreamUrl]]]{0,$safeLimit}"
        val query =
            mapOf(
                "tree" to
                    "_class,name,fullName,displayName,url,$buildTree," +
                    "jobs[_class,name,fullName,displayName,url," +
                    "property[branch[head[_class,id,originName,sourceBranch,target[name],origin[_class]]]]," +
                    "actions[_class,objectDisplayName,objectUrl],$buildTree]",
            )
        val raw = getText(path, query)
        val dto = decodeJson<JobDetailsDto>(raw, path)
        return mapJobTreeItem(
            dto = dto,
            parentPath = null,
            parentIsMultibranch = false,
            profileName = profileName,
            jobAliasResolver = jobAliasResolver,
        )
    }

    suspend fun getWfApiDescribe(
        jenkinsJobPath: String,
        child: String? = null,
        buildNumber: Int,
    ): WfApiResult? {
        val path = "/${JenkinsPathEncoder.buildPath(jenkinsJobPath, child, buildNumber)}/wfapi/describe"
        val raw = getTextOrNullOn404(path) ?: return null
        val dto = decodeJson<WfApiDescribeDto>(raw, path)
        return WfApiResult(
            stages = dto.stages.map { it.toDomain() },
            rawJson = raw,
        )
    }

    suspend fun streamConsoleTo(
        jenkinsJobPath: String,
        child: String? = null,
        buildNumber: Int,
        output: OutputStream,
    ): Long {
        val path = "/${JenkinsPathEncoder.buildPath(jenkinsJobPath, child, buildNumber)}/consoleText"
        val url = buildUrl(path, emptyMap())
        return executeGetStreaming(url) { response ->
            copyChannelWithIdleTimeout(response.bodyAsChannel(), config.idleTimeoutMillis, output, url)
        }
    }

    suspend fun streamConsoleToFile(
        jenkinsJobPath: String,
        child: String? = null,
        buildNumber: Int,
        targetFile: Path,
        replaceExisting: Boolean = true,
    ): Long {
        val path = "/${JenkinsPathEncoder.buildPath(jenkinsJobPath, child, buildNumber)}/consoleText"
        val url = buildUrl(path, emptyMap())
        return executeGetStreaming(url) { response ->
            AtomicFileWriter.beginStagedWrite(targetFile, replaceExisting = replaceExisting).use { staged ->
                val written =
                    copyChannelWithIdleTimeout(response.bodyAsChannel(), config.idleTimeoutMillis, staged.outputStream, url)
                staged.commit()
                written
            }
        }
    }

    suspend fun getConsoleBytes(
        jenkinsJobPath: String,
        child: String? = null,
        buildNumber: Int,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        streamConsoleTo(jenkinsJobPath, child, buildNumber, out)
        return out.toByteArray()
    }

    suspend fun getConsoleText(
        jenkinsJobPath: String,
        child: String? = null,
        buildNumber: Int,
    ): String = getConsoleBytes(jenkinsJobPath, child, buildNumber).toString(StandardCharsets.UTF_8)

    suspend fun getTimestampedConsole(
        jenkinsJobPath: String,
        child: String? = null,
        buildNumber: Int,
    ): String? {
        val path = "/${JenkinsPathEncoder.buildPath(jenkinsJobPath, child, buildNumber)}/timestamps/"
        val query =
            mapOf(
                "time" to "yyyy-MM-dd'T'HH:mm:ss.SSSX",
                "appendLog" to "",
            )
        return try {
            getTextOrNullOn404(path, query)
        } catch (_: RuntimeJksException) {
            null
        }
    }

    suspend fun getTestReport(
        jenkinsJobPath: String,
        child: String? = null,
        buildNumber: Int,
    ): TestReportResult? {
        val path = "/${JenkinsPathEncoder.buildPath(jenkinsJobPath, child, buildNumber)}/testReport/api/json"
        val raw = getTextOrNullOn404(path) ?: return null
        val dto = decodeJson<TestReportDto>(raw, path)
        return TestReportResult(
            summary = dto.toDomain(),
            rawJson = raw,
        )
    }

    suspend fun downloadArtifact(
        jenkinsJobPath: String,
        child: String? = null,
        buildNumber: Int,
        artifactRelativePath: String,
        targetFile: Path,
        replaceExisting: Boolean = true,
    ): Long {
        val encodedRelPath =
            buildString(artifactRelativePath.length + 16) {
                PathNormalizer.forEachSegment(artifactRelativePath) { start, end ->
                    if (isNotEmpty()) append('/')
                    append(JenkinsPathEncoder.encodePathSegment(artifactRelativePath.substring(start, end)))
                }
            }
        val path = "/${JenkinsPathEncoder.buildPath(jenkinsJobPath, child, buildNumber)}/artifact/$encodedRelPath"
        val url = buildUrl(path, emptyMap())
        return executeGetStreaming(
            initialUrl = url,
            redirectScopeJobs = listOf(jenkinsJobPath),
            redirectAllowUnrestricted = false,
        ) { response ->
            AtomicFileWriter.beginStagedWrite(targetFile, replaceExisting = replaceExisting).use { staged ->
                val written =
                    copyChannelWithIdleTimeout(response.bodyAsChannel(), config.idleTimeoutMillis, staged.outputStream, url)
                staged.commit()
                written
            }
        }
    }

    suspend fun streamRawApiGet(
        rawPath: String,
        queryParams: Map<String, String> = emptyMap(),
        configuredJobPaths: Collection<String>,
        allowUnrestrictedApi: Boolean,
        output: OutputStream,
    ): RawApiStreamResult {
        val normalizedPath =
            ApiPathPolicy.validateAndNormalize(
                rawPath = rawPath,
                configuredJobPaths = configuredJobPaths,
                allowUnrestrictedApi = allowUnrestrictedApi,
            )
        val url = buildUrl(normalizedPath, queryParams)
        return executeGetStreaming(
            initialUrl = url,
            redirectScopeJobs = configuredJobPaths,
            redirectAllowUnrestricted = allowUnrestrictedApi,
        ) { response ->
            val written =
                copyChannelWithIdleTimeout(response.bodyAsChannel(), config.idleTimeoutMillis, output, url)
            RawApiStreamResult(
                statusCode = response.status.value,
                contentType = response.headers[HttpHeaders.ContentType],
                bytesWritten = written,
            )
        }
    }

    suspend fun rawApiGetBytes(
        rawPath: String,
        queryParams: Map<String, String> = emptyMap(),
        configuredJobPaths: Collection<String>,
        allowUnrestrictedApi: Boolean,
    ): RawApiBytesResponse {
        val out = ByteArrayOutputStream()
        val res = streamRawApiGet(rawPath, queryParams, configuredJobPaths, allowUnrestrictedApi, out)
        return RawApiBytesResponse(
            statusCode = res.statusCode,
            contentType = res.contentType,
            bytes = out.toByteArray(),
        )
    }

    suspend fun rawApiGet(
        rawPath: String,
        queryParams: Map<String, String> = emptyMap(),
        configuredJobPaths: Collection<String>,
        allowUnrestrictedApi: Boolean,
    ): RawApiResponse {
        val res = rawApiGetBytes(rawPath, queryParams, configuredJobPaths, allowUnrestrictedApi)
        return RawApiResponse(
            statusCode = res.statusCode,
            contentType = res.contentType,
            body = res.bytes.toString(StandardCharsets.UTF_8),
        )
    }

    private suspend fun getText(
        relativePath: String,
        queryParams: Map<String, String> = emptyMap(),
    ): String {
        val url = buildUrl(relativePath, queryParams)
        return executeGetStreaming(url) { response ->
            val out = ByteArrayOutputStream()
            copyChannelWithIdleTimeout(response.bodyAsChannel(), config.idleTimeoutMillis, out, url)
            out.toByteArray().toString(StandardCharsets.UTF_8)
        }
    }

    private suspend fun getTextOrNullOn404(
        relativePath: String,
        queryParams: Map<String, String> = emptyMap(),
    ): String? =
        try {
            getText(relativePath, queryParams)
        } catch (_: NotFoundException) {
            null
        }

    /**
     * Core `AUTH-02`, `AUTH-03`, `API-03` HTTP GET execution with manual redirect handling (max 5 hops):
     * - Checks HTTPS / loopback-only HTTP transport policy on every hop.
     * - Once a redirect leaves [config.origin], credentials are NEVER re-attached even if a later hop
     *   redirects back to [config.origin].
     * - Every redirect target landing on [config.origin] must satisfy [ApiPathPolicy] (refusing
     *   redirects to `/build*` or mutating endpoints).
     * - Enforces [timeoutMillis] per request so stalled servers fail cleanly with exit 15.
     */
    private suspend fun <T> executeGetStreaming(
        initialUrl: String,
        redirectScopeJobs: Collection<String> = emptyList(),
        redirectAllowUnrestricted: Boolean = true,
        allowCrossOriginRedirects: Boolean = true,
        headerTimeoutMillis: Long = config.requestTimeoutMillis,
        consumer: suspend (HttpResponse) -> T,
    ): T {
        var currentUrl = initialUrl
        var leftBoundOrigin = false

        for (hop in 0..MAX_REDIRECT_HOPS) {
            val hopOrigin = parseHopOrigin(currentUrl, isRedirect = hop > 0)
            LoopbackGuard.requireAllowedTransport(
                origin = hopOrigin,
                allowInsecureLocalhost = config.allowInsecureLocalhost,
                hostResolver = hostResolver,
            )

            val isBoundOrigin = hopOrigin == config.origin
            if (!isBoundOrigin) {
                if (!allowCrossOriginRedirects) {
                    throw RuntimeJksException(
                        "Refusing cross-origin redirect to '$hopOrigin' for '${sanitizeUrlForError(initialUrl)}' (AUTH-03)",
                    )
                }
                leftBoundOrigin = true
            }
            if (hop > 0 && isBoundOrigin) {
                validateBoundOriginRedirectPath(currentUrl, redirectScopeJobs, redirectAllowUnrestricted)
            }

            val attachAuth = isBoundOrigin && !leftBoundOrigin
            val hopResult = executeSingleHop(currentUrl, attachAuth, headerTimeoutMillis, consumer)
            when (hopResult) {
                is HopResult.Completed -> return hopResult.value
                is HopResult.Redirect -> {
                    if (hop == MAX_REDIRECT_HOPS) {
                        throw RuntimeJksException("Exceeded maximum of $MAX_REDIRECT_HOPS HTTP redirects for '${sanitizeUrlForError(initialUrl)}'")
                    }
                    currentUrl = hopResult.nextUrl
                }
            }
        }

        throw RuntimeJksException("Exceeded maximum of $MAX_REDIRECT_HOPS HTTP redirects for '${sanitizeUrlForError(initialUrl)}'")
    }

    private sealed interface HopResult<out T> {
        data class Completed<T>(val value: T) : HopResult<T>
        data class Redirect(val nextUrl: String) : HopResult<Nothing>
    }

    // API-03: bound header arrival with `headerTimeoutMillis`, then let streaming bodies run
    // indefinitely as long as chunks arrive within `config.idleTimeoutMillis`.
    private suspend fun <T> executeSingleHop(
        url: String,
        attachAuth: Boolean,
        headerTimeoutMillis: Long,
        consumer: suspend (HttpResponse) -> T,
    ): HopResult<T> =
        executeWithHeaderTimeout(url, "HTTP request", headerTimeoutMillis) { markHeadersReceived ->
            var outcome: HopResult<T>? = null
            httpClient.prepareGet(url) {
                header(HttpHeaders.UserAgent, USER_AGENT)
                if (attachAuth) {
                    header(HttpHeaders.Authorization, basicAuthHeader)
                } else {
                    headers.remove(HttpHeaders.Authorization)
                    headers.remove(HttpHeaders.Cookie)
                }
            }.execute { response ->
                markHeadersReceived()
                outcome = handleHopResponse(url, response, consumer)
            }
            outcome ?: throw RuntimeJksException("Empty HTTP response from '${sanitizeUrlForError(url)}'")
        }

    private suspend fun <T> executeWithHeaderTimeout(
        url: String,
        opLabel: String,
        headerTimeoutMillis: Long,
        block: suspend (markHeadersReceived: () -> Unit) -> T,
    ): T {
        val headersReceived = AtomicBoolean(false)
        val headerTimedOut = AtomicBoolean(false)
        return try {
            coroutineScope {
                val requestJob = async { block { headersReceived.set(true) } }
                val watchdog =
                    launch {
                        delay(headerTimeoutMillis.milliseconds)
                        if (!headersReceived.get()) {
                            headerTimedOut.set(true)
                            requestJob.cancel()
                        }
                    }
                try {
                    requestJob.await()
                } finally {
                    watchdog.cancel()
                }
            }
        } catch (e: CancellationException) {
            if (headerTimedOut.get()) {
                throw RuntimeJksException(
                    "$opLabel timed out waiting for headers after ${headerTimeoutMillis}ms for '${sanitizeUrlForError(url)}'",
                    e,
                )
            }
            throw e
        } catch (e: JksException) {
            throw e
        } catch (e: Exception) {
            throw RuntimeJksException("$opLabel failed for '${sanitizeUrlForError(url)}': ${e.message}", e)
        }
    }

    private suspend fun <T> handleHopResponse(
        url: String,
        response: HttpResponse,
        consumer: suspend (HttpResponse) -> T,
    ): HopResult<T> {
        val status = response.status
        return if (status.value in REDIRECT_STATUS_CODES) {
            val location =
                response.headers[HttpHeaders.Location]
                    ?: throw RuntimeJksException(
                        "Received HTTP ${status.value} redirect without Location header from '${sanitizeUrlForError(url)}'",
                    )
            HopResult.Redirect(resolveRedirectUrl(url, location))
        } else {
            ensureSuccessStatus(status, url)
            HopResult.Completed(consumer(response))
        }
    }

    private suspend fun copyChannelWithIdleTimeout(
        channel: ByteReadChannel,
        idleTimeoutMillis: Long,
        output: OutputStream,
        urlForError: String,
    ): Long {
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        var total = 0L
        while (!channel.isClosedForRead) {
            val read =
                try {
                    withTimeout(idleTimeoutMillis.milliseconds) {
                        channel.readAvailable(buffer, 0, buffer.size)
                    }
                } catch (e: TimeoutCancellationException) {
                    throw RuntimeJksException(
                        "HTTP stream stalled (no data received for ${idleTimeoutMillis}ms) for '${sanitizeUrlForError(urlForError)}'",
                        e,
                    )
                }
            if (read < 0) break
            if (read > 0) {
                withContext(ioDispatcher) {
                    output.write(buffer, 0, read)
                }
                total += read
            }
        }
        withContext(ioDispatcher) {
            output.flush()
        }
        return total
    }

    private fun parseHopOrigin(
        url: String,
        isRedirect: Boolean,
    ): Origin =
        try {
            Origin.parse(url)
        } catch (e: UsageException) {
            if (isRedirect) {
                throw RuntimeJksException("Server redirected to unsupported URL '${sanitizeUrlForError(url)}': ${e.message}", e)
            }
            throw e
        }

    private fun validateBoundOriginRedirectPath(
        redirectUrl: String,
        scopeJobs: Collection<String>,
        allowUnrestricted: Boolean,
    ) {
        val rawPath =
            try {
                URI(redirectUrl).rawPath.orEmpty()
            } catch (e: Exception) {
                throw RuntimeJksException("Invalid redirect URL '${sanitizeUrlForError(redirectUrl)}'", e)
            }

        val prefix = config.contextPathPrefix
        val relativePath =
            PathNormalizer.stripContextPathPrefix(rawPath, prefix, allowExactMatch = true)?.ifEmpty { "/" }
                ?: throw RuntimeJksException(
                    "Refusing redirect to path '$rawPath' outside configured context path '$prefix' (AUTH-03)",
                )

        if (!ApiPathPolicy.isAllowedReadPathOnBoundOrigin(relativePath, scopeJobs, allowUnrestricted)) {
            throw RuntimeJksException(
                "Refusing redirect to non-read or out-of-scope path '$relativePath' on Jenkins origin '${config.origin}' (AUTH-03)",
            )
        }
    }

    private fun resolveRedirectUrl(
        currentUrl: String,
        location: String,
    ): String =
        try {
            URI(currentUrl).resolve(location).toASCIIString()
        } catch (e: IllegalArgumentException) {
            throw RuntimeJksException("Invalid redirect Location '$location' from '${sanitizeUrlForError(currentUrl)}'", e)
        }

    private fun ensureSuccessStatus(
        status: HttpStatusCode,
        url: String,
    ) {
        val code = status.value
        if (code in 200..299) return
        val safeUrl = sanitizeUrlForError(url)
        when (code) {
            401 -> throw AuthException("Jenkins authentication failed (HTTP 401) for '$safeUrl'")
            403 -> throw ForbiddenException("Jenkins authorization denied (HTTP 403) for '$safeUrl'")
            404 -> throw NotFoundException("Jenkins resource not found (HTTP 404) at '$safeUrl'")
            else -> throw RuntimeJksException("Jenkins returned HTTP $code for '$safeUrl'")
        }
    }

    private fun buildUrl(
        relativePath: String,
        queryParams: Map<String, String>,
    ): String {
        val cleanPath = relativePath.trimStart('/')
        val base = "${config.normalizedBaseUrl}/$cleanPath"
        if (queryParams.isEmpty()) return base
        val encodedQuery =
            queryParams.entries.joinToString("&") { (k, v) ->
                val ek = URLEncoder.encode(k, StandardCharsets.UTF_8)
                if (v.isEmpty()) ek else "$ek=${URLEncoder.encode(v, StandardCharsets.UTF_8)}"
            }
        return "$base?$encodedQuery"
    }

    private inline fun <reified T> decodeJson(
        raw: String,
        endpoint: String,
    ): T =
        try {
            jenkinsJson.decodeFromString<T>(raw)
        } catch (e: SerializationException) {
            throw RuntimeJksException("Failed to decode Jenkins JSON from '$endpoint': ${e.message}", e)
        }

    private data class PostOutcome(
        val statusCode: Int,
        val location: String?,
        val body: String,
    )

    private suspend fun fetchCrumbOrNull(): Pair<String, String>? {
        val url = buildUrl("/crumbIssuer/api/json", emptyMap())
        val raw =
            try {
                executeGetStreaming(
                    initialUrl = url,
                    allowCrossOriginRedirects = false,
                ) { response ->
                    copyChannelCapped(response.bodyAsChannel(), config.idleTimeoutMillis, MAX_POST_BODY_BYTES, url)
                }
            } catch (_: NotFoundException) {
                return null
            }
        val dto = decodeJson<CrumbDto>(raw, "/crumbIssuer/api/json")
        return validateCrumb(dto)
    }

    private fun validateCrumb(dto: CrumbDto): Pair<String, String>? {
        val field = dto.crumbRequestField.trim()
        val value = dto.crumb
        if (value.isBlank()) return null
        // AUTH-02/AUTH-03: reject invalid or sensitive header names and control chars in crumb values.
        if (!RFC9110_HEADER_TOKEN_REGEX.matches(field) || field.lowercase() in FORBIDDEN_CRUMB_HEADERS) {
            throw RuntimeJksException("Jenkins crumbIssuer returned disallowed header name '$field'")
        }
        if (AsciiTables.hasControlChars(value, includeDel = true)) {
            throw RuntimeJksException("Jenkins crumbIssuer returned control characters in crumb value")
        }
        return field to value
    }

    private suspend fun executePostSingleHop(
        url: String,
        formBody: String,
        crumb: Pair<String, String>?,
    ): PostOutcome {
        val targetOrigin = parseHopOrigin(url, isRedirect = false)
        LoopbackGuard.requireAllowedTransport(
            origin = targetOrigin,
            allowInsecureLocalhost = config.allowInsecureLocalhost,
            hostResolver = hostResolver,
        )
        if (targetOrigin != config.origin) {
            throw AuthException("Refusing POST to unbound origin '$targetOrigin' (expected '${config.origin}')")
        }

        return executeWithHeaderTimeout(url, "HTTP POST", config.requestTimeoutMillis) { markHeadersReceived ->
            var outcome: PostOutcome? = null
            httpClient.preparePost(url) {
                header(HttpHeaders.UserAgent, USER_AGENT)
                header(HttpHeaders.Authorization, basicAuthHeader)
                if (crumb != null) {
                    header(crumb.first, crumb.second)
                }
                if (formBody.isNotEmpty()) {
                    setBody(TextContent(formBody, ContentType.Application.FormUrlEncoded))
                }
            }.execute { response ->
                markHeadersReceived()
                val body = copyChannelCapped(response.bodyAsChannel(), config.idleTimeoutMillis, MAX_POST_BODY_BYTES, url)
                outcome =
                    PostOutcome(
                        statusCode = response.status.value,
                        location = response.headers[HttpHeaders.Location],
                        body = body,
                    )
            }
            outcome ?: throw RuntimeJksException("Empty HTTP response from '${sanitizeUrlForError(url)}'")
        }
    }

    private suspend fun copyChannelCapped(
        channel: ByteReadChannel,
        idleTimeoutMillis: Long,
        maxBytes: Int,
        urlForError: String,
    ): String {
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        val out = ByteArrayOutputStream()
        var total = 0
        while (!channel.isClosedForRead && total < maxBytes) {
            val toRead = minOf(buffer.size, maxBytes - total)
            val read =
                try {
                    withTimeout(idleTimeoutMillis.milliseconds) {
                        channel.readAvailable(buffer, 0, toRead)
                    }
                } catch (e: TimeoutCancellationException) {
                    throw RuntimeJksException(
                        "HTTP stream stalled (no data received for ${idleTimeoutMillis}ms) for '${sanitizeUrlForError(urlForError)}'",
                        e,
                    )
                }
            if (read < 0) break
            if (read > 0) {
                out.write(buffer, 0, read)
                total += read
            }
        }
        return out.toByteArray().toString(StandardCharsets.UTF_8)
    }

    private fun parseTriggerResponse(
        outcome: PostOutcome,
        url: String,
    ): TriggerResult {
        // TRIGGER-05: live Jenkins 2.580.3 returns 201 Created for a new queue item and 303 See Other
        // pointing at the existing `/queue/item/<id>/` when an identical trigger is already queued.
        // Never follow any redirect on POST; validate Location strictly on the bound origin.
        val isAcceptedTrigger =
            outcome.statusCode == HttpStatusCode.Created.value ||
                outcome.statusCode == HttpStatusCode.SeeOther.value
        if (outcome.statusCode in REDIRECT_STATUS_CODES && outcome.statusCode != HttpStatusCode.SeeOther.value) {
            throw RuntimeJksException(
                "Refusing HTTP ${outcome.statusCode} redirect on POST to '${sanitizeUrlForError(url)}' (AUTH-03)",
            )
        }
        if (!isAcceptedTrigger) {
            ensureSuccessStatus(HttpStatusCode.fromValue(outcome.statusCode), url)
            throw RuntimeJksException(
                "Expected HTTP 201 Created (or 303 See Other) from build trigger '${sanitizeUrlForError(url)}', got HTTP ${outcome.statusCode}",
            )
        }
        val rawLocation =
            outcome.location?.takeIf { it.isNotBlank() }
                ?: throw TriggerAcceptedLocationException(
                    "Jenkins accepted build trigger (HTTP ${outcome.statusCode}) for '${sanitizeUrlForError(url)}' " +
                        "but omitted the queue Location header.",
                )
        return parseBoundQueueLocation(url, rawLocation)
    }

    private fun parseBoundQueueLocation(
        requestUrl: String,
        rawLocation: String,
    ): TriggerResult {
        val resolvedUrl =
            try {
                resolveRedirectUrl(requestUrl, rawLocation)
            } catch (e: RuntimeJksException) {
                throw TriggerAcceptedLocationException(e.message, extractedQueueId = null, cause = e)
            }
        val safeResolvedUrl = sanitizeUrlForError(resolvedUrl)
        val uri =
            try {
                URI(resolvedUrl)
            } catch (e: Exception) {
                throw TriggerAcceptedLocationException("Invalid queue Location URI '$safeResolvedUrl'", null, e)
            }
        val fallbackQueueId = extractSafeQueueIdFromPath(uri)

        val locationOrigin =
            try {
                parseHopOrigin(resolvedUrl, isRedirect = true)
            } catch (e: RuntimeJksException) {
                throw TriggerAcceptedLocationException(e.message, extractedQueueId = fallbackQueueId, cause = e)
            }
        if (locationOrigin != config.origin) {
            throw TriggerAcceptedLocationException(
                "Jenkins returned queue Location '$safeResolvedUrl' on unbound origin '$locationOrigin' (expected '${config.origin}')",
                extractedQueueId = fallbackQueueId,
            )
        }
        if (!uri.rawQuery.isNullOrEmpty() || !uri.rawFragment.isNullOrEmpty()) {
            throw TriggerAcceptedLocationException(
                "Unexpected query/fragment in queue Location header '$safeResolvedUrl'",
                extractedQueueId = null,
            )
        }
        val rawPath = uri.rawPath.orEmpty()
        val prefix = config.contextPathPrefix
        val relativePath =
            PathNormalizer.stripContextPathPrefix(rawPath, prefix, allowExactMatch = false)
                ?: throw TriggerAcceptedLocationException(
                    "Queue Location path '$rawPath' is outside configured context path '$prefix'",
                    extractedQueueId = fallbackQueueId,
                )
        val match =
            QUEUE_LOCATION_PATH_REGEX.matchEntire(relativePath)
                ?: throw TriggerAcceptedLocationException(
                    "Jenkins returned unexpected queue Location path '$relativePath' for '${sanitizeUrlForError(requestUrl)}'",
                    extractedQueueId = null,
                )
        val queueId =
            match.groupValues[1].toLongOrNull()?.takeIf { it > 0L }
                ?: throw TriggerAcceptedLocationException(
                    "Invalid non-positive queue item ID in Location header '$resolvedUrl'",
                    extractedQueueId = null,
                )
        return TriggerResult(queueId = queueId, queueUrl = resolvedUrl)
    }

    private fun extractSafeQueueIdFromPath(uri: URI): Long? {
        if (!uri.rawQuery.isNullOrEmpty() || !uri.rawFragment.isNullOrEmpty()) return null
        val rawPath = uri.rawPath.orEmpty()
        if (".." in rawPath) return null
        val match = FALLBACK_QUEUE_PATH_REGEX.matchEntire(rawPath) ?: return null
        return match.groupValues[1].toLongOrNull()?.takeIf { it > 0L }
    }

    private fun encodeFormParams(params: Map<String, String>): String =
        params.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, StandardCharsets.UTF_8)}=${URLEncoder.encode(v, StandardCharsets.UTF_8)}"
        }

    private fun mapJobTreeItem(
        dto: JobDetailsDto,
        parentPath: String?,
        parentIsMultibranch: Boolean,
        profileName: String,
        jobAliasResolver: (String) -> String,
    ): JobTreeItem {
        val fullName = dto.fullName ?: if (parentPath != null) "$parentPath/${dto.name}" else dto.name
        val selfIsMultibranch = dto.clazz?.contains("MultiBranch", ignoreCase = true) == true
        val decodedName = PercentCodec.decodePreservingPlus(dto.name)
        val isMultibranchChild = parentIsMultibranch && parentPath != null
        val displayJob = jobAliasResolver(if (isMultibranchChild) parentPath else fullName)
        // COMMANDS-02: canonical child uses PercentCodec.decodePreservingPlus(name), never displayName;
        // when displayName differs (e.g. PR/MR titles), carry it separately as `title`.
        val childName = if (isMultibranchChild) decodedName else null
        val title = if (isMultibranchChild) dto.displayName?.takeIf { it.isNotBlank() && it != decodedName } else null
        val changeRequest = if (isMultibranchChild) dto.extractChangeRequestInfo(decodedName, title, allowNameFallback = true) else null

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

    private fun sanitizeUrlForError(url: String): String =
        try {
            val uri = URI(url)
            val origin = Origin.parse(url).canonical()
            val path = uri.rawPath ?: ""
            "$origin$path"
        } catch (_: Exception) {
            url.substringBefore('?')
                .substringBefore('#')
                .replace(URL_USERINFO_REGEX, "$1<redacted>@")
        }

    companion object {
        const val MAX_REDIRECT_HOPS: Int = 5
        private const val CONNECT_TIMEOUT_SECONDS: Long = 15L
        private const val STREAM_BUFFER_BYTES: Int = 16 * 1024
        private const val MAX_POST_BODY_BYTES: Int = 64 * 1024
        private const val USER_AGENT: String = "jkscli/0.2"
        private val REDIRECT_STATUS_CODES: Set<Int> = setOf(301, 302, 303, 307, 308)
        private val QUEUE_LOCATION_PATH_REGEX: Regex = Regex("""^/queue/item/([0-9]+)/?$""")
        private val FALLBACK_QUEUE_PATH_REGEX: Regex = Regex("""^(?:/[^/?#]+)*/queue/item/([0-9]+)/?$""")
        private val URL_USERINFO_REGEX: Regex = Regex("""^([A-Za-z][A-Za-z0-9+.\-]*://)[^/@]+@""")
        private val RFC9110_HEADER_TOKEN_REGEX: Regex = Regex("""^[!#$%&'*+\-.^_`|~0-9A-Za-z]+$""")
        private val FORBIDDEN_CRUMB_HEADERS: Set<String> =
            setOf(
                "authorization",
                "cookie",
                "host",
                "content-length",
                "content-type",
                "transfer-encoding",
                "connection",
                "user-agent",
            )

        private fun createHttpClient(
            config: JenkinsConnectionConfig,
            engine: HttpClientEngine?,
        ): HttpClient =
            if (engine != null) {
                HttpClient(engine) {
                    followRedirects = false
                    expectSuccess = false
                }
            } else {
                val sslContext = config.tlsTrustPemPath?.let { TlsContextFactory.buildSslContext(it) }
                HttpClient(Java) {
                    followRedirects = false
                    expectSuccess = false
                    this.engine {
                        config {
                            connectTimeout(Duration.ofSeconds(CONNECT_TIMEOUT_SECONDS))
                            if (sslContext != null) {
                                sslContext(sslContext)
                            }
                        }
                    }
                }
            }

        fun findDownstreamRuns(
            parentJobPath: String,
            parentNumber: Int,
            candidates: Collection<RunSummary>,
            jobPathForCandidate: (RunSummary) -> String = { it.job },
        ): List<DownstreamRunRef> {
            val normalizedParent = parentJobPath.trim('/')
            return candidates
                .filter { candidate ->
                    candidate.number != null &&
                        candidate.causes.any { cause ->
                            cause.kind == CauseKind.UPSTREAM &&
                                cause.upstreamProject?.trim('/') == normalizedParent &&
                                cause.upstreamBuild == parentNumber
                        }
                }
                .map { candidate ->
                    DownstreamRunRef(
                        runId = candidate.runId,
                        jobPath = jobPathForCandidate(candidate),
                        number = candidate.number!!,
                        status = candidate.status,
                        url = candidate.url,
                    )
                }
        }
    }
}

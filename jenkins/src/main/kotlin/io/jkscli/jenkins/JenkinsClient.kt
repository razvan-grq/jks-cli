package io.jkscli.jenkins

import io.jkscli.core.io.AtomicFileWriter
import io.jkscli.core.model.ArtifactInfo
import io.jkscli.core.model.AuthException
import io.jkscli.core.model.BuildParameter
import io.jkscli.core.model.CauseKind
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
import io.jkscli.core.model.StageSummary
import io.jkscli.core.model.TestReportSummary
import io.jkscli.core.model.WhoAmI
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.java.Java
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.time.Duration
import java.util.Base64

data class JenkinsConnectionConfig(
    val baseUrl: String,
    val user: String,
    val token: String,
    val tlsTrustPemPath: Path? = null,
    val allowInsecureLocalhost: Boolean = false,
) {
    val normalizedBaseUrl: String = Origin.normalizeBaseUrl(baseUrl)
    val origin: Origin = Origin.parse(normalizedBaseUrl)

    override fun toString(): String =
        "JenkinsConnectionConfig(baseUrl=$normalizedBaseUrl, user=$user, token=<redacted>)"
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
)

data class RawApiResponse(
    val statusCode: Int,
    val contentType: String?,
    val body: String,
)

/**
 * Ktor-based read-only (M1) Jenkins HTTP client enforcing SPEC S1, S5, S6, and R29:
 * - Basic auth (`user:token`) sent ONLY to [config.origin] over HTTPS (or loopback-only HTTP when enabled).
 * - Manual redirect loop (max 5 hops) stripping `Authorization` and `Cookie` on any origin change (S1).
 * - Context path prefix support (e.g. `https://host/jenkins`).
 * - Batched `tree=` queries (S6) and graceful 404 degradation for `wfapi`, `testReport`, and Timestamper.
 */
class JenkinsClient private constructor(
    val config: JenkinsConnectionConfig,
    private val hostResolver: HostResolver,
    private val httpClient: HttpClient,
) : AutoCloseable by httpClient {
    constructor(
        config: JenkinsConnectionConfig,
        engine: HttpClientEngine? = null,
        hostResolver: HostResolver = SystemHostResolver,
    ) : this(
        config = config,
        hostResolver = hostResolver,
        httpClient = createHttpClient(config, engine),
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
                "tree" to "name,fullName,property[parameterDefinitions[name,type,description,choices,defaultParameterValue[value]]]",
            )
        val raw = getText(path, query)
        val dto = decodeJson<JobDetailsDto>(raw, path)
        return dto.property.flatMap { it.parameterDefinitions.orEmpty() }.map { it.toDomain() }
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

    /**
     * Fetches a folder or multibranch project tree in a single batched `tree=` API call (S6).
     */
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
                "tree" to "name,fullName,displayName,url,$buildTree,jobs[name,fullName,displayName,url,$buildTree]",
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

    /**
     * Fetches Pipeline Stage View metadata (`wfapi/describe`), degrading cleanly to `null` on HTTP 404 (R8).
     */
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

    suspend fun getConsoleText(
        jenkinsJobPath: String,
        child: String? = null,
        buildNumber: Int,
    ): String {
        val path = "/${JenkinsPathEncoder.buildPath(jenkinsJobPath, child, buildNumber)}/consoleText"
        return getText(path)
    }

    /**
     * Fetches Timestamper ISO-8601 console log (`/timestamps/?time=yyyy-MM-dd'T'HH:mm:ss.SSSX&appendLog`),
     * degrading cleanly to `null` when Timestamper is absent (404) or unavailable (R9, Phase 0 #6).
     */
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

    /**
     * Fetches JUnit test report summary (`testReport/api/json`), degrading cleanly to `null` on HTTP 404 (R11).
     */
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

    /**
     * Downloads an archived artifact directly to [targetFile] atomically (R10, R20),
     * following S1 origin-checked redirects (stripping auth/cookies on external hosts such as S3).
     */
    suspend fun downloadArtifact(
        jenkinsJobPath: String,
        child: String? = null,
        buildNumber: Int,
        artifactRelativePath: String,
        targetFile: Path,
    ): Long {
        val encodedRelPath =
            artifactRelativePath
                .split('/')
                .filter { it.isNotEmpty() }
                .joinToString("/") { JenkinsPathEncoder.encodePathSegment(it) }
        val path = "/${JenkinsPathEncoder.buildPath(jenkinsJobPath, child, buildNumber)}/artifact/$encodedRelPath"
        return executeGetStreaming(buildUrl(path, emptyMap())) { response ->
            val stream = response.bodyAsChannel().toInputStream()
            AtomicFileWriter.writeStream(targetFile, stream)
        }
    }

    /**
     * Read-only `jks api <path>` escape hatch (R29, S5).
     */
    suspend fun rawApiGet(
        rawPath: String,
        queryParams: Map<String, String> = emptyMap(),
        configuredJobPaths: Collection<String>,
        allowUnrestrictedApi: Boolean,
    ): RawApiResponse {
        val normalizedPath =
            ApiPathPolicy.validateAndNormalize(
                rawPath = rawPath,
                configuredJobPaths = configuredJobPaths,
                allowUnrestrictedApi = allowUnrestrictedApi,
            )
        return executeGetStreaming(buildUrl(normalizedPath, queryParams)) { response ->
            RawApiResponse(
                statusCode = response.status.value,
                contentType = response.headers[HttpHeaders.ContentType],
                body = response.bodyAsText(),
            )
        }
    }

    private suspend fun getText(
        relativePath: String,
        queryParams: Map<String, String> = emptyMap(),
    ): String =
        executeGetStreaming(buildUrl(relativePath, queryParams)) { response ->
            response.bodyAsText()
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
     * Core S1 HTTP GET execution with manual redirect handling (max 5 hops):
     * - Checks HTTPS / loopback-only HTTP transport policy on every hop.
     * - Attaches `Authorization: Basic` ONLY when the hop origin matches [config.origin].
     * - Strips `Authorization` and `Cookie` on any origin change.
     */
    private suspend fun <T> executeGetStreaming(
        initialUrl: String,
        consumer: suspend (HttpResponse) -> T,
    ): T {
        var currentUrl = initialUrl

        for (hop in 0..MAX_REDIRECT_HOPS) {
            val hopOrigin = Origin.parse(currentUrl)
            LoopbackGuard.requireAllowedTransport(
                origin = hopOrigin,
                allowInsecureLocalhost = config.allowInsecureLocalhost,
                hostResolver = hostResolver,
            )

            val isBoundOrigin = hopOrigin == config.origin
            var nextUrl: String? = null
            var result: T? = null
            var completed = false

            try {
                httpClient.prepareGet(currentUrl) {
                    header(HttpHeaders.UserAgent, USER_AGENT)
                    if (isBoundOrigin) {
                        header(HttpHeaders.Authorization, basicAuthHeader)
                    } else {
                        // Explicitly ensure credentials and cookies are never sent cross-origin (S1).
                        headers.remove(HttpHeaders.Authorization)
                        headers.remove(HttpHeaders.Cookie)
                    }
                }.execute { response ->
                    val status = response.status
                    if (status.value in REDIRECT_STATUS_CODES) {
                        val location =
                            response.headers[HttpHeaders.Location]
                                ?: throw RuntimeJksException(
                                    "Received HTTP ${status.value} redirect without Location header from '$currentUrl'",
                                )
                        nextUrl = resolveRedirectUrl(currentUrl, location)
                    } else {
                        ensureSuccessStatus(status, currentUrl)
                        result = consumer(response)
                        completed = true
                    }
                }
            } catch (e: JksException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw RuntimeJksException(
                    "HTTP request failed for '${sanitizeUrlForError(currentUrl)}': ${e.message}",
                    e,
                )
            }

            if (completed) {
                @Suppress("UNCHECKED_CAST")
                return result as T
            }

            if (nextUrl != null) {
                if (hop == MAX_REDIRECT_HOPS) {
                    throw RuntimeJksException("Exceeded maximum of $MAX_REDIRECT_HOPS HTTP redirects for '$initialUrl'")
                }
                currentUrl = nextUrl
            }
        }

        throw RuntimeJksException("Exceeded maximum of $MAX_REDIRECT_HOPS HTTP redirects for '$initialUrl'")
    }

    private fun resolveRedirectUrl(
        currentUrl: String,
        location: String,
    ): String =
        try {
            URI(currentUrl).resolve(location).toASCIIString()
        } catch (e: IllegalArgumentException) {
            throw RuntimeJksException("Invalid redirect Location '$location' from '$currentUrl'", e)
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

    private fun mapJobTreeItem(
        dto: JobDetailsDto,
        parentPath: String?,
        parentIsMultibranch: Boolean,
        profileName: String,
        jobAliasResolver: (String) -> String,
    ): JobTreeItem {
        val fullName = dto.fullName ?: if (parentPath != null) "$parentPath/${dto.name}" else dto.name
        val selfIsMultibranch = dto.clazz?.contains("MultiBranch", ignoreCase = true) == true
        val displayJob =
            if (parentIsMultibranch && parentPath != null) {
                jobAliasResolver(parentPath)
            } else {
                jobAliasResolver(fullName)
            }
        val childName =
            if (parentIsMultibranch && parentPath != null) {
                dto.displayName ?: safeDecodeName(dto.name)
            } else {
                null
            }

        return JobTreeItem(
            fullName = fullName,
            name = dto.name,
            displayName = dto.displayName,
            url = dto.url,
            builds =
                dto.builds.map {
                    it.toRunSummary(
                        profileName = profileName,
                        jobDisplayName = displayJob,
                        child = childName,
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

    private fun safeDecodeName(raw: String): String =
        try {
            URLDecoder.decode(raw, StandardCharsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            raw
        }

    private fun sanitizeUrlForError(url: String): String =
        try {
            val uri = URI(url)
            val origin = Origin.parse(url).canonical()
            val path = uri.rawPath ?: ""
            "$origin$path"
        } catch (_: Exception) {
            url.substringBefore('?')
        }

    companion object {
        const val MAX_REDIRECT_HOPS: Int = 5
        private const val CONNECT_TIMEOUT_SECONDS: Long = 15L
        private const val USER_AGENT: String = "jkscli/0.1"
        private val REDIRECT_STATUS_CODES: Set<Int> = setOf(301, 302, 303, 307, 308)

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

        /**
         * Links candidate runs triggered by [parentJobPath] #[parentNumber] via `UpstreamCause`
         * or Pipeline's `BuildUpstreamCause` (Phase 0 #3, R3, R6).
         */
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

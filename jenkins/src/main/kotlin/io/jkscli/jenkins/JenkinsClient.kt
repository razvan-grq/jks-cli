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
import io.jkscli.core.model.Spec
import io.jkscli.core.model.StageSummary
import io.jkscli.core.model.TestReportSummary
import io.jkscli.core.model.UsageException
import io.jkscli.core.model.WhoAmI
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.java.Java
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerializationException
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.time.Duration
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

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
)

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
@Spec("AUTH-02", "AUTH-03", "API-01", "API-03", "IO-01", "NAMING-02")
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
            artifactRelativePath
                .split('/')
                .filter { it.isNotEmpty() }
                .joinToString("/") { JenkinsPathEncoder.encodePathSegment(it) }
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
    ): HopResult<T> {
        val headersReceived = AtomicBoolean(false)
        val headerTimedOut = AtomicBoolean(false)
        return try {
            coroutineScope {
                val requestJob =
                    async {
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
                            headersReceived.set(true)
                            outcome = handleHopResponse(url, response, consumer)
                        }
                        outcome ?: throw RuntimeJksException("Empty HTTP response from '${sanitizeUrlForError(url)}'")
                    }
                val watchdog =
                    launch {
                        delay(headerTimeoutMillis)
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
                    "HTTP request timed out waiting for headers after ${headerTimeoutMillis}ms for '${sanitizeUrlForError(url)}'",
                    e,
                )
            }
            throw e
        } catch (e: JksException) {
            throw e
        } catch (e: Exception) {
            throw RuntimeJksException(
                "HTTP request failed for '${sanitizeUrlForError(url)}': ${e.message}",
                e,
            )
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
                    withTimeout(idleTimeoutMillis) {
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
                output.write(buffer, 0, read)
                total += read
            }
        }
        output.flush()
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
            if (prefix.isNotEmpty() && rawPath.startsWith(prefix)) {
                rawPath.removePrefix(prefix).ifEmpty { "/" }
            } else {
                rawPath.ifEmpty { "/" }
            }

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
                dto.displayName ?: decodePathSegment(dto.name)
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

    /**
     * Decodes a Jenkins percent-encoded path segment without turning literal `+` into space (`NAMING-02`).
     */
    private fun decodePathSegment(raw: String): String =
        try {
            URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8)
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
        private const val STREAM_BUFFER_BYTES: Int = 16 * 1024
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

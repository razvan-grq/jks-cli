package io.jnkscli.jenkins.fixtures

import io.jnkscli.core.model.JenkinsPathEncoder
import io.jnkscli.core.model.Origin
import io.jnkscli.core.model.RunStatus
import io.jnkscli.core.model.Spec
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@DslMarker
annotation class JenkinsTestDsl

data class RecordedRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String>,
    val body: String? = null,
)

@Spec("RELEASE-02")
class MockJenkinsServer(
    val baseUrl: String,
    val engine: MockEngine,
    private val requests: CopyOnWriteArrayList<RecordedRequest>,
) {
    val recordedRequests: List<RecordedRequest>
        get() = requests.toList()
}

fun givenJenkins(
    baseUrl: String = "https://jenkins.example.com",
    block: JenkinsServerBuilder.() -> Unit,
): MockJenkinsServer {
    val builder = JenkinsServerBuilder(Origin.normalizeBaseUrl(baseUrl))
    builder.block()
    return builder.build()
}

@JenkinsTestDsl
class JenkinsServerBuilder internal constructor(
    private val baseUrl: String,
) {
    private var whoAmIUser: String = "jdoe"
    private var whoAmIAuthenticated: Boolean = true
    private var requiredBasicAuth: String? = null
    private var requiredCrumb: Pair<String, String>? = null
    private val jobs = LinkedHashMap<String, JobSpec>()
    private val queueItems = LinkedHashMap<Long, QueueItemSpec>()
    private val triggerQueueIds = LinkedHashMap<String, Long>()
    private var nextAutoQueueId: Long = 100L
    private val customRoutes = LinkedHashMap<String, MockRoute>()
    private val dynamicRoutes = LinkedHashMap<String, () -> MockRoute>()
    private val externalRoutes = LinkedHashMap<String, MockRoute>()

    fun whoAmI(
        user: String = "jdoe",
        authenticated: Boolean = true,
    ) {
        whoAmIUser = user
        whoAmIAuthenticated = authenticated
    }

    fun requireAuth(
        user: String,
        token: String,
    ) {
        val encoded =
            kotlin.io.encoding.Base64.encode("$user:$token".encodeToByteArray())
        requiredBasicAuth = "Basic $encoded"
    }

    fun requireCrumb(
        headerName: String = "Jenkins-Crumb",
        crumbValue: String = "mock-crumb-123",
    ) {
        requiredCrumb = headerName to crumbValue
    }

    fun triggerReturnsQueueId(
        jobPath: String,
        queueId: Long,
        child: String? = null,
    ) {
        val key = "${jobPath.trim('/')}${if (child != null) ":$child" else ""}"
        triggerQueueIds[key] = queueId
    }

    fun job(
        path: String,
        block: JobBuilder.() -> Unit = {},
    ) {
        val cleanPath = path.trim('/')
        val existing = jobs.getOrPut(cleanPath) { JobSpec(cleanPath) }
        JobBuilder(existing, this).block()
    }

    fun queueItem(
        id: Long,
        jobPath: String,
        child: String? = null,
        why: String? = "Waiting for next available executor",
        cancelled: Boolean = false,
        executableNumber: Int? = null,
        user: String? = "jdoe",
    ) {
        queueItems[id] =
            QueueItemSpec(
                id = id,
                jobPath = jobPath.trim('/'),
                child = child,
                why = why,
                cancelled = cancelled,
                executableNumber = executableNumber,
                user = user,
            )
    }

    fun rawEndpoint(
        relativePath: String,
        body: String,
        status: Int = 200,
        contentType: String = ContentType.Application.Json.toString(),
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        val normalized = if (relativePath.startsWith("/")) relativePath else "/$relativePath"
        customRoutes["$baseUrl$normalized"] =
            MockRoute(status = status, body = body, contentType = contentType, extraHeaders = extraHeaders)
    }

    fun dynamicEndpoint(
        relativePath: String,
        contentType: String = ContentType.Application.Json.toString(),
        handler: () -> Pair<Int, String>,
    ) {
        val normalized = if (relativePath.startsWith("/")) relativePath else "/$relativePath"
        dynamicRoutes["$baseUrl$normalized"] = {
            val (status, body) = handler()
            MockRoute(status = status, body = body, contentType = contentType)
        }
    }

    fun rawBytesEndpoint(
        relativePath: String,
        bytes: ByteArray,
        status: Int = 200,
        contentType: String = ContentType.Application.OctetStream.toString(),
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        val normalized = if (relativePath.startsWith("/")) relativePath else "/$relativePath"
        customRoutes["$baseUrl$normalized"] =
            MockRoute(status = status, body = "", contentType = contentType, extraHeaders = extraHeaders, rawBytes = bytes)
    }

    fun redirect(
        relativePath: String,
        location: String,
        status: Int = 302,
    ) {
        val normalized = if (relativePath.startsWith("/")) relativePath else "/$relativePath"
        customRoutes["$baseUrl$normalized"] =
            MockRoute(
                status = status,
                body = "",
                contentType = ContentType.Text.Plain.toString(),
                extraHeaders = mapOf(HttpHeaders.Location to location),
            )
    }

    fun externalUrl(
        fullUrl: String,
        body: String,
        status: Int = 200,
        contentType: String = ContentType.Application.OctetStream.toString(),
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        externalRoutes[fullUrl] =
            MockRoute(status = status, body = body, contentType = contentType, extraHeaders = extraHeaders)
    }

    internal fun ensureJob(path: String): JobSpec = jobs.getOrPut(path.trim('/')) { JobSpec(path.trim('/')) }

    internal fun build(): MockJenkinsServer {
        val routes = LinkedHashMap<String, MockRoute>()
        registerDefaultRoutes(routes)
        routes.putAll(customRoutes)
        routes.putAll(externalRoutes)

        val recorded = CopyOnWriteArrayList<RecordedRequest>()
        val boundOrigin = Origin.parse(baseUrl)

        val engine =
            MockEngine { request ->
                val fullUrl = request.url.toString()
                val pathWithoutQuery = fullUrl.substringBefore('?')
                val headerMap =
                    request.headers.entries().associate { (k, v) -> k to v.joinToString(", ") }

                val bodyText = (request.body as? TextContent)?.text
                recorded.add(
                    RecordedRequest(
                        method = request.method.value,
                        url = fullUrl,
                        headers = headerMap,
                        body = bodyText,
                    ),
                )

                val reqOrigin = Origin.parse(fullUrl)
                val expectedAuth = requiredBasicAuth
                if (expectedAuth != null && reqOrigin == boundOrigin) {
                    val actualAuth = request.headers[HttpHeaders.Authorization]
                    if (actualAuth != expectedAuth) {
                        return@MockEngine respond(
                            content = "Unauthorized",
                            status = HttpStatusCode.Unauthorized,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Text.Plain.toString()),
                        )
                    }
                }

                val expectedCrumb = requiredCrumb
                if (request.method == HttpMethod.Post && expectedCrumb != null && reqOrigin == boundOrigin) {
                    if (request.headers[expectedCrumb.first] != expectedCrumb.second) {
                        return@MockEngine respond(
                            content = "No valid crumb was included in the request",
                            status = HttpStatusCode.Forbidden,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Text.Plain.toString()),
                        )
                    }
                }

                val methodKey = "${request.method.value} $pathWithoutQuery"
                val matched =
                    dynamicRoutes[methodKey]?.invoke()
                        ?: dynamicRoutes[fullUrl]?.invoke()
                        ?: dynamicRoutes[pathWithoutQuery]?.invoke()
                        ?: customRoutes[methodKey]
                        ?: customRoutes[fullUrl]
                        ?: customRoutes[pathWithoutQuery]
                        ?: externalRoutes[fullUrl]
                        ?: externalRoutes[pathWithoutQuery]
                        ?: routes[methodKey]
                        ?: routes[fullUrl]
                        ?: routes[pathWithoutQuery]
                if (matched == null) {
                    respond(
                        content = "Not Found: $pathWithoutQuery",
                        status = HttpStatusCode.NotFound,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Text.Plain.toString()),
                    )
                } else {
                    val responseHeaders =
                        buildMap<String, List<String>> {
                            put(HttpHeaders.ContentType, listOf(matched.contentType))
                            for ((k, v) in matched.extraHeaders) {
                                put(k, listOf(v))
                            }
                        }
                    val responseHeadersObj =
                        headersOf(*responseHeaders.entries.map { it.key to it.value }.toTypedArray())
                    if (matched.rawBytes != null) {
                        respond(
                            content = matched.rawBytes,
                            status = HttpStatusCode.fromValue(matched.status),
                            headers = responseHeadersObj,
                        )
                    } else {
                        respond(
                            content = matched.body,
                            status = HttpStatusCode.fromValue(matched.status),
                            headers = responseHeadersObj,
                        )
                    }
                }
            }

        return MockJenkinsServer(baseUrl = baseUrl, engine = engine, requests = recorded)
    }

    private fun registerDefaultRoutes(routes: MutableMap<String, MockRoute>) {
        // /crumbIssuer/api/json (when requireCrumb is configured)
        val crumbSpec = requiredCrumb
        if (crumbSpec != null) {
            val crumbJson =
                buildJsonObject {
                    put("_class", "hudson.security.csrf.DefaultCrumbIssuer")
                    put("crumbRequestField", crumbSpec.first)
                    put("crumb", crumbSpec.second)
                }.toString()
            routes["$baseUrl/crumbIssuer/api/json"] = MockRoute(200, crumbJson, ContentType.Application.Json.toString())
        }

        // /whoAmI/api/json
        val whoAmIJson =
            buildJsonObject {
                put("_class", "hudson.security.WhoAmI")
                put("anonymous", !whoAmIAuthenticated)
                put("authenticated", whoAmIAuthenticated)
                put("authorities", buildJsonArray { if (whoAmIAuthenticated) add(JsonPrimitive("authenticated")) })
                put("name", whoAmIUser)
            }.toString()
        routes["$baseUrl/whoAmI/api/json"] = MockRoute(200, whoAmIJson, ContentType.Application.Json.toString())

        // /queue/api/json and /queue/item/<id>/api/json
        val queueJsonItems = mutableListOf<JsonObject>()
        for (item in queueItems.values) {
            val itemJson = renderQueueItemJson(item)
            queueJsonItems.add(itemJson)
            routes["$baseUrl/queue/item/${item.id}/api/json"] =
                MockRoute(200, itemJson.toString(), ContentType.Application.Json.toString())
        }
        routes["$baseUrl/queue/api/json"] =
            MockRoute(
                200,
                buildJsonObject { put("items", JsonArray(queueJsonItems)) }.toString(),
                ContentType.Application.Json.toString(),
            )

        // Register folder trees for parent folders of configured jobs
        val folderChildren = LinkedHashMap<String, MutableList<JobSpec>>()
        for (job in jobs.values) {
            val slashIdx = job.path.lastIndexOf('/')
            if (slashIdx > 0) {
                val folderPath = job.path.substring(0, slashIdx)
                folderChildren.getOrPut(folderPath) { mutableListOf() }.add(job)
            }
        }
        for ((folderPath, childJobs) in folderChildren) {
            val folderUrl = "$baseUrl/${JenkinsPathEncoder.jobPath(folderPath)}"
            val folderJson =
                buildJsonObject {
                    put("_class", "com.cloudbees.hudson.plugins.folder.Folder")
                    put("name", folderPath.substringAfterLast('/'))
                    put("fullName", folderPath)
                    put("url", "$folderUrl/")
                    put(
                        "jobs",
                        buildJsonArray {
                            for (childJob in childJobs) {
                                add(renderJobJson(childJob))
                            }
                        },
                    )
                }.toString()
            routes["$folderUrl/api/json"] = MockRoute(200, folderJson, ContentType.Application.Json.toString())
        }

        // Register each job, child, run, wfapi, console, timestamper, testReport, and artifact
        for (job in jobs.values) {
            val jobUrl = "$baseUrl/${JenkinsPathEncoder.jobPath(job.path)}"
            routes["$jobUrl/api/json"] =
                MockRoute(200, renderJobJson(job).toString(), ContentType.Application.Json.toString())
            registerTriggerRoutes(routes, jobUrl, job.path, child = null, hasParams = job.params.isNotEmpty())

            for (run in job.runs.values) {
                registerRunRoutes(routes, job.path, child = null, run = run)
            }

            for (childSpec in job.children.values) {
                val childUrl = "$baseUrl/${JenkinsPathEncoder.jobPath(job.path, childSpec.name)}"
                routes["$childUrl/api/json"] =
                    MockRoute(
                        200,
                        renderChildJobJson(job, childSpec).toString(),
                        ContentType.Application.Json.toString(),
                    )
                registerTriggerRoutes(routes, childUrl, job.path, child = childSpec.name, hasParams = childSpec.params.isNotEmpty())
                for (run in childSpec.runs.values) {
                    registerRunRoutes(routes, job.path, child = childSpec.name, run = run)
                }
            }
        }
    }

    private fun registerRunRoutes(
        routes: MutableMap<String, MockRoute>,
        jobPath: String,
        child: String?,
        run: RunSpec,
    ) {
        val buildBase = "$baseUrl/${JenkinsPathEncoder.buildPath(jobPath, child, run.number)}"
        routes["$buildBase/api/json"] =
            MockRoute(200, renderRunJson(jobPath, child, run).toString(), ContentType.Application.Json.toString())

        val console = run.consoleTextOverride ?: synthesizeConsole(run, includeTimestamps = false)
        routes["$buildBase/consoleText"] =
            MockRoute(200, console, ContentType.Text.Plain.toString())

        if (!run.timestamperDisabled) {
            val tsConsole = run.timestampedConsoleOverride ?: synthesizeConsole(run, includeTimestamps = true)
            routes["$buildBase/timestamps/"] =
                MockRoute(200, tsConsole, ContentType.Text.Plain.toString())
        }

        if (!run.wfApiDisabled) {
            routes["$buildBase/wfapi/describe"] =
                MockRoute(200, renderWfApiJson(run).toString(), ContentType.Application.Json.toString())
        }

        if (run.testReport != null) {
            routes["$buildBase/testReport/api/json"] =
                MockRoute(200, renderTestReportJson(run.testReport!!).toString(), ContentType.Application.Json.toString())
        }

        for ((relPath, artifactSpec) in run.artifacts) {
            val encodedRel =
                relPath.split('/').filter { it.isNotEmpty() }.joinToString("/") { JenkinsPathEncoder.encodePathSegment(it) }
            val artifactUrl = "$buildBase/artifact/$encodedRel"
            if (artifactSpec.redirectTo != null) {
                routes[artifactUrl] =
                    MockRoute(
                        status = 302,
                        body = "",
                        contentType = ContentType.Text.Plain.toString(),
                        extraHeaders = mapOf(HttpHeaders.Location to artifactSpec.redirectTo),
                    )
            } else {
                routes[artifactUrl] =
                    MockRoute(
                        status = 200,
                        body = artifactSpec.content,
                        contentType = ContentType.Application.OctetStream.toString(),
                    )
            }
        }
    }

    private fun renderJobJson(job: JobSpec): JsonObject =
        buildJsonObject {
            put("_class", if (job.children.isNotEmpty()) "org.jenkinsci.plugins.workflow.multibranch.WorkflowMultiBranchProject" else "org.jenkinsci.plugins.workflow.job.WorkflowJob")
            put("name", job.path.substringAfterLast('/'))
            put("fullName", job.path)
            put("url", "$baseUrl/${JenkinsPathEncoder.jobPath(job.path, child = null)}/")
            put("property", renderParamProperties(job.params))
            put(
                "builds",
                buildJsonArray {
                    for (run in job.runs.values.sortedByDescending { it.number }) {
                        add(renderRunJson(job.path, child = null, run = run))
                    }
                },
            )
            if (job.children.isNotEmpty()) {
                put(
                    "jobs",
                    buildJsonArray {
                        for (childSpec in job.children.values) {
                            add(renderChildJobJson(job, childSpec))
                        }
                    },
                )
            }
        }

    private fun registerTriggerRoutes(
        routes: MutableMap<String, MockRoute>,
        jobUrl: String,
        jobPath: String,
        child: String?,
        hasParams: Boolean,
    ) {
        val key = "$jobPath${if (child != null) ":$child" else ""}"
        val queueId = triggerQueueIds[key] ?: nextAutoQueueId++
        val location = "$baseUrl/queue/item/$queueId/"
        val created =
            MockRoute(
                status = 201,
                body = "",
                contentType = ContentType.Text.Plain.toString(),
                extraHeaders = mapOf(HttpHeaders.Location to location),
            )
        if (hasParams) {
            routes["POST $jobUrl/build"] =
                MockRoute(
                    status = 400,
                    body = "Nothing is submitted (parameterized job requires /buildWithParameters)",
                    contentType = ContentType.Text.Plain.toString(),
                )
            routes["POST $jobUrl/buildWithParameters"] = created
        } else {
            routes["POST $jobUrl/build"] = created
            routes["POST $jobUrl/buildWithParameters"] = created
        }
    }

    private fun renderChildJobJson(
        job: JobSpec,
        childSpec: ChildJobSpec,
    ): JsonObject =
        buildJsonObject {
            val encodedName = JenkinsPathEncoder.encodeBranchJobName(childSpec.name)
            put("_class", "org.jenkinsci.plugins.workflow.job.WorkflowJob")
            put("name", encodedName)
            put("fullName", "${job.path}/$encodedName")
            put("displayName", childSpec.displayNameOverride ?: childSpec.name)
            put("url", "$baseUrl/${JenkinsPathEncoder.jobPath(job.path, childSpec.name)}/")
            put("property", renderChildProperties(childSpec))
            val cr = childSpec.changeRequest
            if (cr != null && (cr.title != null || cr.url != null)) {
                put(
                    "actions",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("_class", "jenkins.scm.api.metadata.ObjectMetadataAction")
                                if (cr.title != null) put("objectDisplayName", cr.title)
                                if (cr.url != null) put("objectUrl", cr.url)
                            },
                        )
                    },
                )
            }
            put(
                "builds",
                buildJsonArray {
                    for (run in childSpec.runs.values.sortedByDescending { it.number }) {
                        add(renderRunJson(job.path, child = childSpec.name, run = run))
                    }
                },
            )
        }

    private fun renderChildProperties(childSpec: ChildJobSpec): JsonArray {
        val base = renderParamProperties(childSpec.params)
        val cr = childSpec.changeRequest
        val nonCrHead = childSpec.branchHeadClass
        if (cr == null && nonCrHead == null) return base
        if (cr != null && cr.provider == "unknown") return base
        return buildJsonArray {
            base.forEach { add(it) }
            add(
                buildJsonObject {
                    put("_class", "org.jenkinsci.plugins.workflow.multibranch.BranchJobProperty")
                    put(
                        "branch",
                        buildJsonObject {
                            put("name", childSpec.name)
                            put(
                                "head",
                                if (cr != null) {
                                    val headClass =
                                        when (cr.provider) {
                                            "gitlab" -> "io.jenkins.plugins.gitlabbranchsource.MergeRequestSCMHead"
                                            else -> "org.jenkinsci.plugins.github_branch_source.PullRequestSCMHead"
                                        }
                                    buildJsonObject {
                                        put("_class", headClass)
                                        put("id", cr.id)
                                        put("name", childSpec.name)
                                        if (cr.sourceBranch != null) {
                                            if (cr.provider == "gitlab") {
                                                put("originName", cr.sourceBranch)
                                            } else {
                                                put("sourceBranch", cr.sourceBranch)
                                            }
                                        }
                                        if (cr.targetBranch != null) {
                                            put("target", buildJsonObject { put("name", cr.targetBranch) })
                                        }
                                        if (cr.originClass != null) {
                                            put("origin", buildJsonObject { put("_class", cr.originClass) })
                                        }
                                    }
                                } else {
                                    buildJsonObject {
                                        put("_class", nonCrHead!!)
                                        put("name", childSpec.name)
                                    }
                                },
                            )
                        },
                    )
                },
            )
        }
    }

    private fun renderParamProperties(params: List<ParamDefSpec>): JsonArray =
        if (params.isEmpty()) {
            JsonArray(emptyList())
        } else {
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("_class", "hudson.model.ParametersDefinitionProperty")
                        put(
                            "parameterDefinitions",
                            buildJsonArray {
                                for (p in params) {
                                    add(
                                        buildJsonObject {
                                            put("_class", "hudson.model.${p.type}")
                                            put("name", p.name)
                                            put("type", p.type)
                                            if (p.description != null) put("description", p.description)
                                            if (p.choices.isNotEmpty()) {
                                                put("choices", buildJsonArray { p.choices.forEach { add(JsonPrimitive(it)) } })
                                            }
                                            if (p.default != null || p.isPassword) {
                                                put(
                                                    "defaultParameterValue",
                                                    buildJsonObject {
                                                        put(
                                                            "_class",
                                                            if (p.isPassword) "hudson.model.PasswordParameterValue" else "hudson.model.StringParameterValue",
                                                        )
                                                        if (!p.isPassword) {
                                                            put("value", p.default)
                                                        }
                                                    },
                                                )
                                            }
                                        },
                                    )
                                }
                            },
                        )
                    },
                )
            }
        }

    private fun renderRunJson(
        jobPath: String,
        child: String?,
        run: RunSpec,
    ): JsonObject =
        buildJsonObject {
            put("_class", "org.jenkinsci.plugins.workflow.job.WorkflowRun")
            put("number", run.number)
            put("id", run.number.toString())
            put("displayName", "#${run.number}")
            put("building", run.building)
            put("inProgress", run.building)
            if (!run.building && run.result != null) {
                put("result", run.result.wireName.uppercase())
            }
            put("timestamp", run.timestampMillis)
            put("duration", run.durationMillis)
            put("estimatedDuration", run.durationMillis)
            put("url", "$baseUrl/${JenkinsPathEncoder.buildPath(jobPath, child, run.number)}/")
            put(
                "actions",
                buildJsonArray {
                    if (run.paramValues.isNotEmpty()) {
                        add(
                            buildJsonObject {
                                put("_class", "hudson.model.ParametersAction")
                                put(
                                    "parameters",
                                    buildJsonArray {
                                        for (pv in run.paramValues) {
                                            add(
                                                buildJsonObject {
                                                    put(
                                                        "_class",
                                                        if (pv.isPassword) "hudson.model.PasswordParameterValue" else "hudson.model.StringParameterValue",
                                                    )
                                                    put("name", pv.name)
                                                    if (!pv.isPassword && pv.value != null) {
                                                        put("value", pv.value)
                                                    }
                                                },
                                            )
                                        }
                                    },
                                )
                            },
                        )
                    }
                    add(
                        buildJsonObject {
                            put("_class", "hudson.model.CauseAction")
                            put(
                                "causes",
                                buildJsonArray {
                                    if (run.user != null) {
                                        add(
                                            buildJsonObject {
                                                put("_class", "hudson.model.Cause\$UserIdCause")
                                                put("shortDescription", "Started by user ${run.user}")
                                                put("userId", run.user)
                                                put("userName", run.user)
                                            },
                                        )
                                    }
                                    if (run.upstreamProject != null && run.upstreamBuild != null) {
                                        add(
                                            buildJsonObject {
                                                put("_class", "org.jenkinsci.plugins.workflow.support.steps.build.BuildUpstreamCause")
                                                put(
                                                    "shortDescription",
                                                    "Started by upstream project \"${run.upstreamProject}\" build number ${run.upstreamBuild}",
                                                )
                                                put("upstreamProject", run.upstreamProject)
                                                put("upstreamBuild", run.upstreamBuild)
                                                put("upstreamUrl", "${JenkinsPathEncoder.jobPath(run.upstreamProject)}/")
                                            },
                                        )
                                    }
                                },
                            )
                        },
                    )
                    // Include an empty `{}` action just like real Jenkins `WorkflowRun` payloads!
                    add(buildJsonObject {})
                },
            )
            put(
                "artifacts",
                buildJsonArray {
                    for (relPath in run.artifacts.keys) {
                        val fileName = relPath.substringAfterLast('/')
                        add(
                            buildJsonObject {
                                put("fileName", fileName)
                                put("displayPath", relPath)
                                put("relativePath", relPath)
                            },
                        )
                    }
                },
            )
        }

    private fun renderQueueItemJson(item: QueueItemSpec): JsonObject =
        buildJsonObject {
            put(
                "_class",
                if (item.cancelled || item.executableNumber != null) "hudson.model.Queue\$LeftItem" else "hudson.model.Queue\$WaitingItem",
            )
            put("id", item.id)
            if (item.why != null) put("why", item.why)
            put("blocked", false)
            put("buildable", false)
            put("stuck", false)
            put("cancelled", item.cancelled)
            put("inQueueSince", 1797516143588L)
            put(
                "task",
                buildJsonObject {
                    put("name", item.child ?: item.jobPath.substringAfterLast('/'))
                    put("url", "$baseUrl/${JenkinsPathEncoder.jobPath(item.jobPath, item.child)}/")
                },
            )
            if (item.executableNumber != null) {
                put(
                    "executable",
                    buildJsonObject {
                        put("_class", "org.jenkinsci.plugins.workflow.job.WorkflowRun")
                        put("number", item.executableNumber)
                        put("url", "$baseUrl/${JenkinsPathEncoder.buildPath(item.jobPath, item.child, item.executableNumber)}/")
                    },
                )
            }
            if (item.user != null) {
                put(
                    "actions",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("_class", "hudson.model.CauseAction")
                                put(
                                    "causes",
                                    buildJsonArray {
                                        add(
                                            buildJsonObject {
                                                put("_class", "hudson.model.Cause\$UserIdCause")
                                                put("userId", item.user)
                                                put("userName", item.user)
                                            },
                                        )
                                    },
                                )
                            },
                        )
                    },
                )
            }
        }

    private fun renderWfApiJson(run: RunSpec): JsonObject =
        buildJsonObject {
            put("id", run.number.toString())
            put("name", "#${run.number}")
            put("status", if (run.building) "IN_PROGRESS" else (run.result?.wireName?.uppercase() ?: "SUCCESS"))
            put("startTimeMillis", run.timestampMillis)
            put("endTimeMillis", run.timestampMillis + run.durationMillis)
            put("durationMillis", run.durationMillis)
            put("queueDurationMillis", 5L)
            put("pauseDurationMillis", 0L)
            put(
                "stages",
                buildJsonArray {
                    var cursor = run.timestampMillis
                    run.stages.forEachIndexed { idx, st ->
                        add(
                            buildJsonObject {
                                put("id", (idx + 1).toString())
                                put("name", st.name)
                                put("status", st.status)
                                put("startTimeMillis", cursor)
                                put("durationMillis", st.durationMillis)
                                put("pauseDurationMillis", 0L)
                            },
                        )
                        cursor += st.durationMillis
                    }
                },
            )
        }

    private fun renderTestReportJson(report: TestReportSpec): JsonObject =
        buildJsonObject {
            put("_class", "hudson.tasks.junit.TestResult")
            put("passCount", report.passCount)
            put("failCount", report.failCount)
            put("skipCount", report.skipCount)
            put("duration", report.durationSeconds)
            put(
                "suites",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("name", report.suiteName)
                            put("duration", report.durationSeconds)
                            put(
                                "cases",
                                buildJsonArray {
                                    repeat(report.passCount) { idx ->
                                        add(buildJsonObject { put("name", "pass$idx"); put("status", "PASSED"); put("skipped", false) })
                                    }
                                    repeat(report.failCount) { idx ->
                                        add(buildJsonObject { put("name", "fail$idx"); put("status", "FAILED"); put("skipped", false) })
                                    }
                                    repeat(report.skipCount) { idx ->
                                        add(buildJsonObject { put("name", "skip$idx"); put("status", "SKIPPED"); put("skipped", true) })
                                    }
                                },
                            )
                        },
                    )
                },
            )
        }

    private fun synthesizeConsole(
        run: RunSpec,
        includeTimestamps: Boolean,
    ): String {
        val sb = StringBuilder()
        var ts = Instant.ofEpochMilli(run.timestampMillis)
        fun line(text: String) {
            if (includeTimestamps) {
                sb.append(ts.toString()).append("  ").append(text).append('\n')
            } else {
                sb.append(text).append('\n')
            }
        }

        if (run.stages.isEmpty()) {
            line("Started by user ${run.user ?: "system"}")
            line("Finished: ${run.result?.wireName?.uppercase() ?: "RUNNING"}")
            return sb.toString()
        }

        for (stage in run.stages) {
            line("[Pipeline] stage")
            line("[Pipeline] { (${stage.name})")
            if (stage.waitMillis != null) {
                line("[Pipeline] node")
                ts = ts.plusMillis(stage.waitMillis)
                line("Running on mock-agent in /workspace/${stage.name}")
                line("[Pipeline] {")
                line("Executing ${stage.name}")
                ts = ts.plusMillis((stage.durationMillis - stage.waitMillis).coerceAtLeast(10L))
                line("[Pipeline] }")
                line("[Pipeline] // node")
            } else {
                line("Executing ${stage.name}")
                ts = ts.plusMillis(stage.durationMillis.coerceAtLeast(10L))
            }
            line("[Pipeline] }")
            line("[Pipeline] // stage")
        }
        line("Finished: ${run.result?.wireName?.uppercase() ?: "RUNNING"}")
        return sb.toString()
    }
}

@JenkinsTestDsl
class JobBuilder internal constructor(
    private val spec: JobSpec,
    private val server: JenkinsServerBuilder,
) {
    fun param(
        name: String,
        choices: List<String> = emptyList(),
        default: String? = null,
        type: String = if (choices.isNotEmpty()) "ChoiceParameterDefinition" else "StringParameterDefinition",
        description: String? = null,
        isPassword: Boolean = false,
    ) {
        spec.params.add(ParamDefSpec(name, type, description, default, choices, isPassword))
    }

    fun child(
        name: String,
        block: ChildJobBuilder.() -> Unit,
    ) {
        val childSpec = spec.children.getOrPut(name) { ChildJobSpec(name) }
        ChildJobBuilder(spec.path, childSpec, server).block()
    }

    fun run(
        number: Int,
        result: RunStatus = RunStatus.SUCCESS,
        user: String? = "jdoe",
        building: Boolean = result.isActive,
        duration: Duration = 10.seconds,
        timestampMillis: Long = 1797516147105L,
        upstreamProject: String? = null,
        upstreamBuild: Int? = null,
        block: RunBuilder.() -> Unit = {},
    ) {
        val runSpec =
            RunSpec(
                number = number,
                result = if (building) null else result,
                building = building,
                user = user,
                durationMillis = duration.inWholeMilliseconds,
                timestampMillis = timestampMillis,
                upstreamProject = upstreamProject,
                upstreamBuild = upstreamBuild,
            )
        RunBuilder(spec.path, runSpec, server).block()
        spec.runs[number] = runSpec
    }
}

@JenkinsTestDsl
class ChildJobBuilder internal constructor(
    private val parentJobPath: String,
    private val spec: ChildJobSpec,
    private val server: JenkinsServerBuilder,
) {
    fun displayName(name: String) {
        spec.displayNameOverride = name
    }

    fun branchHead(clazz: String = "jenkins.plugins.git.GitBranchSCMHead") {
        spec.branchHeadClass = clazz
    }

    fun changeRequest(
        id: String,
        sourceBranch: String? = null,
        targetBranch: String? = "main",
        title: String? = null,
        url: String? = null,
        provider: String = "github",
        originClass: String? = "jenkins.scm.api.SCMHeadOrigin\$Default",
    ) {
        spec.changeRequest = ChangeRequestSpec(id, sourceBranch, targetBranch, title, url, provider, originClass)
        if (title != null && spec.displayNameOverride == null) {
            spec.displayNameOverride = title
        }
    }

    fun param(
        name: String,
        choices: List<String> = emptyList(),
        default: String? = null,
        type: String = if (choices.isNotEmpty()) "ChoiceParameterDefinition" else "StringParameterDefinition",
        description: String? = null,
        isPassword: Boolean = false,
    ) {
        spec.params.add(ParamDefSpec(name, type, description, default, choices, isPassword))
    }

    fun run(
        number: Int,
        result: RunStatus = RunStatus.SUCCESS,
        user: String? = "jdoe",
        building: Boolean = result.isActive,
        duration: Duration = 10.seconds,
        timestampMillis: Long = 1797516147105L,
        upstreamProject: String? = null,
        upstreamBuild: Int? = null,
        block: RunBuilder.() -> Unit = {},
    ) {
        val runSpec =
            RunSpec(
                number = number,
                result = if (building) null else result,
                building = building,
                user = user,
                durationMillis = duration.inWholeMilliseconds,
                timestampMillis = timestampMillis,
                upstreamProject = upstreamProject,
                upstreamBuild = upstreamBuild,
            )
        RunBuilder("$parentJobPath/${spec.name}", runSpec, server).block()
        spec.runs[number] = runSpec
    }
}

@JenkinsTestDsl
class RunBuilder internal constructor(
    private val currentProjectPath: String,
    private val spec: RunSpec,
    private val server: JenkinsServerBuilder,
) {
    fun paramValue(
        name: String,
        value: String?,
        isPassword: Boolean = false,
    ) {
        spec.paramValues.add(ParamValueSpec(name, value, isPassword))
    }

    fun stage(
        name: String,
        duration: Duration = 10.seconds,
        wait: Duration? = null,
        status: String = "SUCCESS",
    ) {
        spec.stages.add(
            StageSpec(
                name = name,
                durationMillis = duration.inWholeMilliseconds,
                waitMillis = wait?.inWholeMilliseconds,
                status = status,
            ),
        )
    }

    fun consoleText(text: String) {
        spec.consoleTextOverride = text
    }

    fun disableWfApi() {
        spec.wfApiDisabled = true
    }

    fun disableTimestamper() {
        spec.timestamperDisabled = true
    }

    fun testReport(
        passCount: Int,
        failCount: Int = 0,
        skipCount: Int = 0,
        suiteName: String = "unit",
        durationSeconds: Double = 1.0,
    ) {
        spec.testReport = TestReportSpec(passCount, failCount, skipCount, suiteName, durationSeconds)
    }

    fun artifact(
        relativePath: String,
        content: String,
    ) {
        spec.artifacts[relativePath] = ArtifactSpec(content = content, redirectTo = null)
    }

    fun artifactRedirect(
        relativePath: String,
        redirectUrl: String,
    ) {
        spec.artifacts[relativePath] = ArtifactSpec(content = "", redirectTo = redirectUrl)
    }

    fun downstream(
        jobPath: String,
        number: Int,
        result: RunStatus = RunStatus.SUCCESS,
        child: String? = null,
        block: RunBuilder.() -> Unit = {},
    ) {
        val downstreamJob = server.ensureJob(jobPath)
        val downstreamRun =
            RunSpec(
                number = number,
                result = if (result.isActive) null else result,
                building = result.isActive,
                user = null,
                durationMillis = 5_000L,
                timestampMillis = spec.timestampMillis + 1_000L,
                upstreamProject = currentProjectPath,
                upstreamBuild = spec.number,
            )
        RunBuilder(jobPath.trim('/'), downstreamRun, server).block()
        if (child != null) {
            val childSpec = downstreamJob.children.getOrPut(child) { ChildJobSpec(child) }
            childSpec.runs[number] = downstreamRun
        } else {
            downstreamJob.runs[number] = downstreamRun
        }
    }
}

internal class MockRoute(
    val status: Int,
    val body: String,
    val contentType: String,
    val extraHeaders: Map<String, String> = emptyMap(),
    val rawBytes: ByteArray? = null,
)

internal data class QueueItemSpec(
    val id: Long,
    val jobPath: String,
    val child: String?,
    val why: String?,
    val cancelled: Boolean,
    val executableNumber: Int?,
    val user: String?,
)

internal class JobSpec(
    val path: String,
) {
    val params = mutableListOf<ParamDefSpec>()
    val runs = LinkedHashMap<Int, RunSpec>()
    val children = LinkedHashMap<String, ChildJobSpec>()
}

internal data class ChangeRequestSpec(
    val id: String,
    val sourceBranch: String?,
    val targetBranch: String?,
    val title: String?,
    val url: String?,
    val provider: String,
    val originClass: String? = "jenkins.scm.api.SCMHeadOrigin\$Default",
)

internal class ChildJobSpec(
    val name: String,
) {
    val params = mutableListOf<ParamDefSpec>()
    val runs = LinkedHashMap<Int, RunSpec>()
    var displayNameOverride: String? = null
    var changeRequest: ChangeRequestSpec? = null
    var branchHeadClass: String? = null
}

internal data class ParamDefSpec(
    val name: String,
    val type: String,
    val description: String?,
    val default: String?,
    val choices: List<String>,
    val isPassword: Boolean,
)

internal data class ParamValueSpec(
    val name: String,
    val value: String?,
    val isPassword: Boolean,
)

internal data class StageSpec(
    val name: String,
    val durationMillis: Long,
    val waitMillis: Long?,
    val status: String,
)

internal data class TestReportSpec(
    val passCount: Int,
    val failCount: Int,
    val skipCount: Int,
    val suiteName: String,
    val durationSeconds: Double,
)

internal data class ArtifactSpec(
    val content: String,
    val redirectTo: String?,
)

internal class RunSpec(
    val number: Int,
    val result: RunStatus?,
    val building: Boolean,
    val user: String?,
    val durationMillis: Long,
    val timestampMillis: Long,
    val upstreamProject: String?,
    val upstreamBuild: Int?,
) {
    val paramValues = mutableListOf<ParamValueSpec>()
    val stages = mutableListOf<StageSpec>()
    val artifacts = LinkedHashMap<String, ArtifactSpec>()
    var consoleTextOverride: String? = null
    var timestampedConsoleOverride: String? = null
    var wfApiDisabled: Boolean = false
    var timestamperDisabled: Boolean = false
    var testReport: TestReportSpec? = null
}

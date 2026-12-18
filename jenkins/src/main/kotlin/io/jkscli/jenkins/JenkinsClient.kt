package io.jkscli.jenkins

import io.jkscli.core.model.CauseKind
import io.jkscli.core.model.DownstreamRunRef
import io.jkscli.core.model.RunSummary
import io.jkscli.core.model.Spec
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * Facade Jenkins HTTP client composing [JenkinsQueryApi], [JenkinsTriggerApi], and [JenkinsStreamApi]
 * over a shared origin-bound [JenkinsHttpTransport] (`AUTH-02`, `AUTH-03`, `API-01`, `API-03`, `IO-01`,
 * `NAMING-02`, `COMMANDS-02`, `TRIGGER-01`, `TRIGGER-03`, `TRIGGER-04`, `TRIGGER-05`).
 */
@Spec("AUTH-02", "AUTH-03", "API-01", "API-03", "IO-01", "NAMING-02", "COMMANDS-02", "TRIGGER-01", "TRIGGER-03", "TRIGGER-04", "TRIGGER-05")
class JenkinsClient private constructor(
    val config: JenkinsConnectionConfig,
    private val transport: JenkinsHttpTransport,
    private val queries: JenkinsQueryService,
    private val triggers: JenkinsTriggerService,
    private val streams: JenkinsStreamService,
) : AutoCloseable by transport,
    JenkinsQueryApi by queries,
    JenkinsTriggerApi by triggers,
    JenkinsStreamApi by streams {
    private constructor(transport: JenkinsHttpTransport) : this(
        config = transport.config,
        transport = transport,
        queries = JenkinsQueryService(transport),
        triggers = JenkinsTriggerService(transport),
        streams = JenkinsStreamService(transport),
    )

    constructor(config: JenkinsConnectionConfig) : this(
        transport =
            JenkinsHttpTransport(
                config = config,
                hostResolver = SystemHostResolver,
                httpClient = JenkinsHttpSecurity.createHttpClient(config, null),
            ),
    )

    constructor(
        config: JenkinsConnectionConfig,
        engine: HttpClientEngine? = null,
        hostResolver: HostResolver = SystemHostResolver,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(
        transport =
            JenkinsHttpTransport(
                config = config,
                hostResolver = hostResolver,
                httpClient = JenkinsHttpSecurity.createHttpClient(config, engine),
                ioDispatcher = ioDispatcher,
            ),
    )

    companion object {
        const val MAX_REDIRECT_HOPS: Int = JenkinsHttpSecurity.MAX_REDIRECT_HOPS

        fun findDownstreamRuns(
            parentJobPath: String,
            parentNumber: Int,
            candidates: Collection<RunSummary>,
            jobPathForCandidate: (RunSummary) -> String = { it.job },
        ): List<DownstreamRunRef> {
            val normalizedParent = parentJobPath.trim('/')
            return candidates.mapNotNull { candidate ->
                val buildNumber = candidate.number ?: return@mapNotNull null
                val matchesParent =
                    candidate.causes.any { cause ->
                        cause.kind == CauseKind.UPSTREAM &&
                            cause.upstreamProject?.trim('/') == normalizedParent &&
                            cause.upstreamBuild == parentNumber
                    }
                if (!matchesParent) {
                    null
                } else {
                    DownstreamRunRef(
                        runId = candidate.runId,
                        jobPath = jobPathForCandidate(candidate),
                        number = buildNumber,
                        status = candidate.status,
                        url = candidate.url,
                    )
                }
            }
        }
    }
}

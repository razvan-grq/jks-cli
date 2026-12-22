package io.jnkscli.jenkins

import io.jnkscli.core.model.Spec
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
        config = config,
        engine = null,
        hostResolver = SystemHostResolver,
        ioDispatcher = Dispatchers.IO,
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
    }
}

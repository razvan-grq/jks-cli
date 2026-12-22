package io.jnkscli.jenkins

import io.jnkscli.core.model.AuthException
import io.jnkscli.core.model.JnksException
import io.jnkscli.core.model.NotFoundException
import io.jnkscli.core.model.RuntimeJnksException
import io.jnkscli.core.model.Spec
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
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
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.encoding.Base64
import kotlin.time.Duration.Companion.milliseconds

internal data class PostOutcome(
    val statusCode: Int,
    val location: String?,
    val body: String,
)

private sealed interface HopResult<out T> {
    data class Completed<T>(
        val value: T,
    ) : HopResult<T>

    data class Redirect(
        val nextUrl: String,
    ) : HopResult<Nothing>
}

internal data class CsrfCrumb(
    val headerName: String,
    val value: String,
)

/**
 * Core HTTP transport enforcing `AUTH-02`, `AUTH-03`, `API-03`, and `IO-01`:
 * manual redirects (max 5 hops, credential stripping across origins), header & idle timeouts,
 * and bounded/streaming body transfer.
 */
@Spec("AUTH-02", "AUTH-03", "API-03", "IO-01")
internal class JenkinsHttpTransport(
    val config: JenkinsConnectionConfig,
    private val hostResolver: HostResolver,
    private val httpClient: HttpClient,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : AutoCloseable by httpClient {
    private val basicAuthHeader: String =
        "Basic " + Base64.encode("${config.user}:${config.token}".encodeToByteArray())

    fun buildUrl(
        relativePath: String,
        queryParams: Map<String, String> = emptyMap(),
    ): String = JenkinsHttpSecurity.buildUrl(config, relativePath, queryParams)

    suspend fun getText(
        relativePath: String,
        queryParams: Map<String, String> = emptyMap(),
    ): String {
        val url = buildUrl(relativePath, queryParams)
        return executeGetStreaming(url) { response ->
            val out = ByteArrayOutputStream()
            copyChannelWithIdleTimeout(response.bodyAsChannel(), out, url)
            out.toString(Charsets.UTF_8)
        }
    }

    suspend fun getTextOrNullOn404(
        relativePath: String,
        queryParams: Map<String, String> = emptyMap(),
    ): String? =
        try {
            getText(relativePath, queryParams)
        } catch (_: NotFoundException) {
            null
        }

    /**
     * Manual GET redirect loop (max 5 hops) enforcing `AUTH-02`, `AUTH-03`, and `API-03`.
     */
    suspend fun <T> executeGetStreaming(
        initialUrl: String,
        redirectPolicy: RedirectPolicy = RedirectPolicy(),
        headerTimeoutMillis: Long = config.requestTimeoutMillis,
        accept: String = ANY_CONTENT_TYPE,
        consumer: suspend (HttpResponse) -> T,
    ): T {
        var currentUrl = initialUrl
        var leftBoundOrigin = false

        for (hop in 0..JenkinsHttpSecurity.MAX_REDIRECT_HOPS) {
            val isBoundOrigin = verifyHopPolicy(currentUrl, initialUrl, hop, redirectPolicy)
            if (!isBoundOrigin) {
                leftBoundOrigin = true
            }
            val attachAuth = isBoundOrigin && !leftBoundOrigin
            when (val hopResult = executeSingleGetHop(currentUrl, attachAuth, headerTimeoutMillis, accept, consumer)) {
                is HopResult.Completed -> return hopResult.value
                is HopResult.Redirect if hop < JenkinsHttpSecurity.MAX_REDIRECT_HOPS -> currentUrl = hopResult.nextUrl
                is HopResult.Redirect -> throw maxRedirectsExceeded(initialUrl)
            }
        }
        throw maxRedirectsExceeded(initialUrl)
    }

    suspend fun executePostSingleHop(
        url: String,
        formBody: String,
        crumb: CsrfCrumb?,
    ): PostOutcome {
        val targetOrigin = JenkinsHttpSecurity.parseHopOrigin(url, isRedirect = false)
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
                header(HttpHeaders.UserAgent, JenkinsHttpSecurity.USER_AGENT)
                header(HttpHeaders.Authorization, basicAuthHeader)
                if (crumb != null) {
                    header(crumb.headerName, crumb.value)
                }
                if (formBody.isNotEmpty()) {
                    setBody(TextContent(formBody, ContentType.Application.FormUrlEncoded))
                }
            }.execute { response ->
                markHeadersReceived()
                val body = copyChannelCapped(response.bodyAsChannel(), MAX_POST_BODY_BYTES, url).decodeToString()
                outcome =
                    PostOutcome(
                        statusCode = response.status.value,
                        location = response.headers[HttpHeaders.Location],
                        body = body,
                    )
            }
            outcome ?: throw RuntimeJnksException("Empty HTTP response from '${JenkinsHttpSecurity.sanitizeUrlForError(url)}'")
        }
    }

    suspend fun copyChannelWithIdleTimeout(
        channel: ByteReadChannel,
        output: OutputStream,
        urlForError: String,
    ): Long {
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        var total = 0L
        while (!channel.isClosedForRead) {
            val read = readChunkWithIdleTimeout(channel, buffer, buffer.size, urlForError)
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

    suspend fun copyChannelCapped(
        channel: ByteReadChannel,
        maxBytes: Int,
        urlForError: String,
    ): ByteArray {
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        val out = ByteArrayOutputStream()
        var total = 0
        while (!channel.isClosedForRead && total < maxBytes) {
            val toRead = minOf(buffer.size, maxBytes - total)
            val read = readChunkWithIdleTimeout(channel, buffer, toRead, urlForError)
            if (read < 0) break
            if (read > 0) {
                out.write(buffer, 0, read)
                total += read
            }
        }
        return out.toByteArray()
    }

    private fun verifyHopPolicy(
        currentUrl: String,
        initialUrl: String,
        hop: Int,
        redirectPolicy: RedirectPolicy,
    ): Boolean {
        val hopOrigin = JenkinsHttpSecurity.parseHopOrigin(currentUrl, isRedirect = hop > 0)
        // AUTH-02: never downgrade an HTTPS profile to plain HTTP on any redirect hop, even when
        // `allow_insecure_localhost: true` is configured.
        if (hop > 0 && config.origin.isHttps && !hopOrigin.isHttps) {
            throw AuthException(
                "Refusing HTTPS-to-HTTP redirect downgrade to '$hopOrigin' for '${JenkinsHttpSecurity.sanitizeUrlForError(initialUrl)}' (AUTH-02)",
            )
        }
        LoopbackGuard.requireAllowedTransport(
            origin = hopOrigin,
            allowInsecureLocalhost = config.allowInsecureLocalhost,
            hostResolver = hostResolver,
        )
        val isBoundOrigin = hopOrigin == config.origin
        if (!isBoundOrigin && !redirectPolicy.allowCrossOrigin) {
            throw RuntimeJnksException(
                "Refusing cross-origin redirect to '$hopOrigin' for '${JenkinsHttpSecurity.sanitizeUrlForError(initialUrl)}' " +
                    "(AUTH-03). Jenkins may be behind a sign-on proxy, or the profile 'url' may be out of date.",
            )
        }
        if (hop > 0 && isBoundOrigin) {
            JenkinsHttpSecurity.validateBoundOriginRedirectPath(config, currentUrl, redirectPolicy)
        }
        return isBoundOrigin
    }

    // API-03: bound header arrival with `headerTimeoutMillis`, then let streaming bodies run
    // indefinitely as long as chunks arrive within `config.idleTimeoutMillis`.
    private suspend fun <T> executeSingleGetHop(
        url: String,
        attachAuth: Boolean,
        headerTimeoutMillis: Long,
        accept: String,
        consumer: suspend (HttpResponse) -> T,
    ): HopResult<T> =
        executeWithHeaderTimeout(url, "HTTP request", headerTimeoutMillis) { markHeadersReceived ->
            var outcome: HopResult<T>? = null
            httpClient.prepareGet(url) {
                header(HttpHeaders.UserAgent, JenkinsHttpSecurity.USER_AGENT)
                header(HttpHeaders.Accept, accept)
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
            outcome ?: throw RuntimeJnksException("Empty HTTP response from '${JenkinsHttpSecurity.sanitizeUrlForError(url)}'")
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
                throw RuntimeJnksException(
                    "$opLabel timed out waiting for headers after ${headerTimeoutMillis}ms for '${JenkinsHttpSecurity.sanitizeUrlForError(url)}'",
                    e,
                )
            }
            throw e
        } catch (e: JnksException) {
            throw e
        } catch (e: Exception) {
            throw RuntimeJnksException("$opLabel failed for '${JenkinsHttpSecurity.sanitizeUrlForError(url)}': ${e.message}", e)
        }
    }

    private suspend fun <T> handleHopResponse(
        url: String,
        response: HttpResponse,
        consumer: suspend (HttpResponse) -> T,
    ): HopResult<T> {
        val status = response.status
        return if (status.value in JenkinsHttpSecurity.REDIRECT_STATUS_CODES) {
            val location =
                response.headers[HttpHeaders.Location]
                    ?: throw RuntimeJnksException(
                        "Received HTTP ${status.value} redirect without Location header from '${JenkinsHttpSecurity.sanitizeUrlForError(url)}'",
                    )
            HopResult.Redirect(JenkinsHttpSecurity.resolveRedirectUrl(url, location))
        } else {
            JenkinsHttpSecurity.ensureSuccessStatus(status, url)
            HopResult.Completed(consumer(response))
        }
    }

    private suspend fun readChunkWithIdleTimeout(
        channel: ByteReadChannel,
        buffer: ByteArray,
        maxLength: Int,
        urlForError: String,
    ): Int =
        try {
            withTimeout(config.idleTimeoutMillis.milliseconds) {
                channel.readAvailable(buffer, 0, maxLength)
            }
        } catch (e: TimeoutCancellationException) {
            throw RuntimeJnksException(
                "HTTP stream stalled (no data received for ${config.idleTimeoutMillis}ms) for '${JenkinsHttpSecurity.sanitizeUrlForError(urlForError)}'",
                e,
            )
        }

    private fun maxRedirectsExceeded(initialUrl: String): RuntimeJnksException =
        RuntimeJnksException(
            "Exceeded maximum of ${JenkinsHttpSecurity.MAX_REDIRECT_HOPS} HTTP redirects for '${JenkinsHttpSecurity.sanitizeUrlForError(initialUrl)}'",
        )

    companion object {
        const val MAX_POST_BODY_BYTES: Int = 64 * 1024
        private const val ANY_CONTENT_TYPE: String = "*/*"
        private const val STREAM_BUFFER_BYTES: Int = 16 * 1024
    }
}

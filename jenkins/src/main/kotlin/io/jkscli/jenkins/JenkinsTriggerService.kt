package io.jkscli.jenkins

import io.jkscli.core.model.JenkinsPathEncoder
import io.jkscli.core.model.NotFoundException
import io.jkscli.core.model.RuntimeJksException
import io.jkscli.core.model.Spec
import io.jkscli.core.model.TriggerResult
import io.jkscli.core.model.requireUsage
import io.jkscli.core.text.AsciiTables
import io.jkscli.core.text.PathNormalizer
import io.jkscli.core.text.nullIfBlank
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpStatusCode
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

private sealed interface QueueLocationCheck {
    data class Valid(
        val result: TriggerResult,
    ) : QueueLocationCheck

    data class Rejected(
        val message: String,
        val fallbackQueueId: Long? = null,
        val cause: Throwable? = null,
    ) : QueueLocationCheck
}

/**
 * Implements build triggering, CSRF crumb retry, and strict bound-origin `Location` header
 * verification (`TRIGGER-03`, `TRIGGER-05`, `AUTH-02`, `AUTH-03`).
 */
@Spec("TRIGGER-03", "TRIGGER-05", "AUTH-02", "AUTH-03")
internal class JenkinsTriggerService(
    private val transport: JenkinsHttpTransport,
) : JenkinsTriggerApi {
    override suspend fun triggerBuild(
        jenkinsJobPath: String,
        child: String?,
        params: Map<String, String>,
        hasParameterDefinitions: Boolean,
    ): TriggerResult {
        requireUsage(hasParameterDefinitions || params.isEmpty()) {
            "Cannot pass build parameters to an unparameterized job '$jenkinsJobPath'"
        }
        val endpoint = if (hasParameterDefinitions) "buildWithParameters" else "build"
        val path = "/${JenkinsPathEncoder.jobPath(jenkinsJobPath, child)}/$endpoint"
        val url = transport.buildUrl(path)
        val formBody = if (hasParameterDefinitions && params.isNotEmpty()) encodeFormParams(params) else ""

        var response = transport.executePostSingleHop(url, formBody, crumb = null)
        if (response.statusCode == 403 && response.body.contains("crumb", ignoreCase = true)) {
            val crumb = fetchCrumbOrNull()
            if (crumb != null) {
                response = transport.executePostSingleHop(url, formBody, crumb = crumb)
            }
        }
        return parseTriggerResponse(response, url)
    }

    private suspend fun fetchCrumbOrNull(): CsrfCrumb? {
        val url = transport.buildUrl("/crumbIssuer/api/json")
        val raw =
            try {
                transport.executeGetStreaming(
                    initialUrl = url,
                    redirectPolicy = RedirectPolicy(allowCrossOrigin = false),
                ) { response ->
                    transport.copyChannelCapped(
                        channel = response.bodyAsChannel(),
                        maxBytes = JenkinsHttpTransport.MAX_POST_BODY_BYTES,
                        urlForError = url,
                    )
                }
            } catch (_: NotFoundException) {
                return null
            }
        val dto = decodeJenkinsJson<CrumbDto>(raw, "/crumbIssuer/api/json")
        return validateCrumb(dto)
    }

    private fun validateCrumb(dto: CrumbDto): CsrfCrumb? {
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
        return CsrfCrumb(headerName = field, value = value)
    }

    private fun parseTriggerResponse(
        outcome: PostOutcome,
        url: String,
    ): TriggerResult {
        // TRIGGER-05: live Jenkins 2.580.3 returns 201 Created for a new queue item and 303 See Other
        // pointing at the existing `/queue/item/<id>/` when an identical trigger is already queued.
        // Never follow any redirect on POST; validate Location strictly on the bound origin.
        val statusCode = outcome.statusCode
        val isAcceptedTrigger =
            statusCode == HttpStatusCode.Created.value || statusCode == HttpStatusCode.SeeOther.value
        if (statusCode in JenkinsHttpSecurity.REDIRECT_STATUS_CODES && statusCode != HttpStatusCode.SeeOther.value) {
            throw RuntimeJksException(
                "Refusing HTTP $statusCode redirect on POST to '${JenkinsHttpSecurity.sanitizeUrlForError(url)}' (AUTH-03)",
            )
        }
        if (!isAcceptedTrigger) {
            JenkinsHttpSecurity.ensureSuccessStatus(HttpStatusCode.fromValue(statusCode), url)
            throw RuntimeJksException(
                "Expected HTTP 201 Created (or 303 See Other) from build trigger '${JenkinsHttpSecurity.sanitizeUrlForError(url)}', got HTTP $statusCode",
            )
        }
        val rawLocation =
            outcome.location.nullIfBlank()
                ?: throw TriggerAcceptedLocationException(
                    "Jenkins accepted build trigger (HTTP $statusCode) for '${JenkinsHttpSecurity.sanitizeUrlForError(url)}' " +
                        "but omitted the queue Location header.",
                )
        return when (val check = inspectBoundQueueLocation(url, rawLocation)) {
            is QueueLocationCheck.Valid -> check.result
            is QueueLocationCheck.Rejected ->
                throw TriggerAcceptedLocationException(check.message, check.fallbackQueueId, check.cause)
        }
    }

    private fun inspectBoundQueueLocation(
        requestUrl: String,
        rawLocation: String,
    ): QueueLocationCheck {
        val resolvedUrl =
            try {
                JenkinsHttpSecurity.resolveRedirectUrl(requestUrl, rawLocation)
            } catch (e: RuntimeJksException) {
                return QueueLocationCheck.Rejected(e.message, cause = e)
            }
        val safeResolvedUrl = JenkinsHttpSecurity.sanitizeUrlForError(resolvedUrl)
        val uri =
            try {
                URI(resolvedUrl)
            } catch (e: Exception) {
                return QueueLocationCheck.Rejected("Invalid queue Location URI '$safeResolvedUrl'", cause = e)
            }
        val fallbackQueueId = extractSafeQueueIdFromPath(uri)

        return verifyLocationOriginAndPath(requestUrl, resolvedUrl, safeResolvedUrl, uri, fallbackQueueId)
    }

    private fun verifyLocationOriginAndPath(
        requestUrl: String,
        resolvedUrl: String,
        safeResolvedUrl: String,
        uri: URI,
        fallbackQueueId: Long?,
    ): QueueLocationCheck {
        val locationOrigin =
            try {
                JenkinsHttpSecurity.parseHopOrigin(resolvedUrl, isRedirect = true)
            } catch (e: RuntimeJksException) {
                return QueueLocationCheck.Rejected(e.message, fallbackQueueId = fallbackQueueId, cause = e)
            }
        if (locationOrigin != transport.config.origin) {
            return QueueLocationCheck.Rejected(
                message =
                    "Jenkins returned queue Location '$safeResolvedUrl' on unbound origin '$locationOrigin' " +
                        "(expected '${transport.config.origin}')",
                fallbackQueueId = fallbackQueueId,
            )
        }
        if (!uri.rawQuery.isNullOrEmpty() || !uri.rawFragment.isNullOrEmpty()) {
            return QueueLocationCheck.Rejected("Unexpected query/fragment in queue Location header '$safeResolvedUrl'")
        }
        return parseRelativeQueuePath(requestUrl, resolvedUrl, uri.rawPath.orEmpty(), fallbackQueueId)
    }

    private fun parseRelativeQueuePath(
        requestUrl: String,
        resolvedUrl: String,
        rawPath: String,
        fallbackQueueId: Long?,
    ): QueueLocationCheck {
        val prefix = transport.config.contextPathPrefix
        val relativePath =
            PathNormalizer.stripContextPathPrefix(rawPath, prefix, allowExactMatch = false)
                ?: return QueueLocationCheck.Rejected(
                    message = "Queue Location path '$rawPath' is outside configured context path '$prefix'",
                    fallbackQueueId = fallbackQueueId,
                )
        val match =
            QUEUE_LOCATION_PATH_REGEX.matchEntire(relativePath)
                ?: return QueueLocationCheck.Rejected(
                    "Jenkins returned unexpected queue Location path '$relativePath' for '${JenkinsHttpSecurity.sanitizeUrlForError(requestUrl)}'",
                )
        val queueId =
            match.groupValues[1].toLongOrNull()?.takeIf { it > 0L }
                ?: return QueueLocationCheck.Rejected(
                    "Invalid non-positive queue item ID in Location header '$resolvedUrl'",
                )
        return QueueLocationCheck.Valid(TriggerResult(queueId = queueId, queueUrl = resolvedUrl))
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

    companion object {
        private val QUEUE_LOCATION_PATH_REGEX: Regex = Regex("""^/queue/item/([0-9]+)/?$""")
        private val FALLBACK_QUEUE_PATH_REGEX: Regex = Regex("""^(?:/[^/?#]+)*/queue/item/([0-9]+)/?$""")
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
    }
}

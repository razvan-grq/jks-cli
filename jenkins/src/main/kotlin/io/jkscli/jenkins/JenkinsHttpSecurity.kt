package io.jkscli.jenkins

import io.jkscli.core.model.AuthException
import io.jkscli.core.model.ForbiddenException
import io.jkscli.core.model.NotFoundException
import io.jkscli.core.model.Origin
import io.jkscli.core.model.RuntimeJksException
import io.jkscli.core.model.Spec
import io.jkscli.core.model.UsageException
import io.jkscli.core.text.PathNormalizer
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.java.Java
import io.ktor.http.HttpStatusCode
import java.net.URI
import java.net.URLEncoder
import java.time.Duration

/**
 * [allowCrossOrigin] is opt-in and reserved for artifacts, which Jenkins may serve from external storage.
 * Anywhere else a cross-origin redirect is typically a sign-on page that must not pass for Jenkins data.
 */
internal data class RedirectPolicy(
    val scopeJobs: Collection<String> = emptyList(),
    val allowUnrestricted: Boolean = true,
    val allowCrossOrigin: Boolean = false,
)

/**
 * URL construction, redirect security checks, HTTP status mapping, and Ktor client factory
 * (`AUTH-02`, `AUTH-03`, `API-01`).
 */
@Spec("AUTH-02", "AUTH-03", "API-01")
internal object JenkinsHttpSecurity {
    const val MAX_REDIRECT_HOPS: Int = 5
    val USER_AGENT: String by lazy {
        val version =
            JenkinsHttpSecurity::class.java.getResourceAsStream("/jks-version.properties")?.use { input ->
                java.util.Properties().apply { load(input) }.getProperty("version")?.trim()?.takeIf(String::isNotEmpty)
            } ?: "0.6.3-SNAPSHOT"
        "jkscli/$version"
    }
    val REDIRECT_STATUS_CODES: Set<Int> = setOf(301, 302, 303, 307, 308)

    private const val CONNECT_TIMEOUT_SECONDS: Long = 15L
    private val URL_USERINFO_REGEX: Regex = Regex("""^([A-Za-z][A-Za-z0-9+.\-]*://)[^/@]+@""")

    fun createHttpClient(
        config: JenkinsConnectionConfig,
        engine: HttpClientEngine?,
    ): HttpClient =
        if (engine != null) {
            HttpClient(engine) {
                followRedirects = false
                expectSuccess = false
            }
        } else {
            val sslContext = config.tlsTrustPemPath?.let(TlsContextFactory::buildSslContext)
            HttpClient(Java) {
                followRedirects = false
                expectSuccess = false
                this.engine {
                    config {
                        connectTimeout(Duration.ofSeconds(CONNECT_TIMEOUT_SECONDS))
                        proxy(EnvProxySelector())
                        if (sslContext != null) {
                            sslContext(sslContext)
                        }
                    }
                }
            }
        }

    fun buildUrl(
        config: JenkinsConnectionConfig,
        relativePath: String,
        queryParams: Map<String, String>,
    ): String {
        val cleanPath = relativePath.trimStart('/')
        val base = "${config.normalizedBaseUrl}/$cleanPath"
        if (queryParams.isEmpty()) return base
        val encodedQuery =
            queryParams.entries.joinToString("&") { (k, v) ->
                val ek = URLEncoder.encode(k, Charsets.UTF_8)
                if (v.isEmpty()) ek else "$ek=${URLEncoder.encode(v, Charsets.UTF_8)}"
            }
        return "$base?$encodedQuery"
    }

    fun parseHopOrigin(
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

    fun validateBoundOriginRedirectPath(
        config: JenkinsConnectionConfig,
        redirectUrl: String,
        policy: RedirectPolicy,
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

        if (!ApiPathPolicy.isAllowedReadPathOnBoundOrigin(relativePath, policy.scopeJobs, policy.allowUnrestricted)) {
            throw RuntimeJksException(
                "Refusing redirect to non-read or out-of-scope path '$relativePath' on Jenkins origin '${config.origin}' (AUTH-03)",
            )
        }
    }

    fun resolveRedirectUrl(
        currentUrl: String,
        location: String,
    ): String =
        try {
            URI(currentUrl).resolve(location).toASCIIString()
        } catch (e: IllegalArgumentException) {
            throw RuntimeJksException("Invalid redirect Location '$location' from '${sanitizeUrlForError(currentUrl)}'", e)
        }

    fun ensureSuccessStatus(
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

    fun sanitizeUrlForError(url: String): String =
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
}

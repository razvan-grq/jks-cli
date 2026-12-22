package io.jnkscli.core.model

import io.jnkscli.core.text.nullIfBlank
import java.net.URI
import java.net.URISyntaxException

/**
 * Canonical HTTP(S) origin (`scheme://host[:port]`) used for `AUTH-01`/`AUTH-03` credential binding
 * and redirect origin checks.
 */
@Spec("AUTH-01", "AUTH-03")
data class Origin(
    val scheme: String,
    val host: String,
    val port: Int,
) {
    val isHttps: Boolean
        get() = scheme == "https"

    val defaultPort: Int
        get() = if (isHttps) 443 else 80

    fun canonical(): String =
        buildString {
            append(scheme)
            append("://")
            if (host.contains(':') && !host.startsWith('[')) {
                append('[').append(host).append(']')
            } else {
                append(host)
            }
            if (port != defaultPort) {
                append(':').append(port)
            }
        }

    override fun toString(): String = canonical()

    companion object {
        fun parse(rawUrl: String): Origin {
            val uri = parseUri(rawUrl)
            val scheme =
                requireNotNullUsage(uri.scheme?.lowercase()) {
                    "URL '$rawUrl' is missing a scheme (expected https:// or http://)"
                }
            requireUsage(scheme == "https" || scheme == "http") {
                "Unsupported URL scheme '$scheme' in '$rawUrl' (expected https or http)"
            }
            requireUsage(uri.rawUserInfo.isNullOrEmpty()) {
                "URL must not contain embedded credentials"
            }
            val host =
                requireNotNullUsage(uri.host?.lowercase().nullIfBlank()) {
                    "URL '$rawUrl' is missing a valid host"
                }
            val port =
                when {
                    uri.port != -1 -> uri.port
                    scheme == "https" -> 443
                    else -> 80
                }
            requireUsage(port in 1..65535) {
                "URL '$rawUrl' has invalid port $port"
            }
            return Origin(scheme = scheme, host = host, port = port)
        }

        /**
         * Normalizes a Jenkins base URL: validates origin (no embedded creds), preserves optional
         * context path prefix (e.g. `/jenkins`), strips trailing slashes, and rejects query/fragment.
         */
        fun normalizeBaseUrl(rawUrl: String): String {
            val uri = parseUri(rawUrl)
            val origin = parse(rawUrl)
            requireUsage(uri.rawQuery.isNullOrEmpty() && uri.rawFragment.isNullOrEmpty()) {
                "Jenkins base URL '$rawUrl' must not contain query parameters or fragments"
            }
            val path = (uri.rawPath ?: "").trimEnd('/')
            return if (path.isEmpty()) origin.canonical() else "${origin.canonical()}$path"
        }

        private fun parseUri(rawUrl: String): URI {
            val trimmed = rawUrl.trim()
            requireUsage(trimmed.isNotEmpty()) { "URL cannot be empty" }
            return try {
                URI(trimmed)
            } catch (e: URISyntaxException) {
                throw UsageException("Invalid URL '$rawUrl': ${e.reason}", e)
            }
        }
    }
}

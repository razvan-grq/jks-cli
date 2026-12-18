package io.jkscli.jenkins

import io.jkscli.core.model.Spec
import io.jkscli.core.text.nullIfBlank
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

/**
 * Environment-aware HTTP(S) [ProxySelector] honoring `HTTPS_PROXY`/`https_proxy`,
 * `HTTP_PROXY`/`http_proxy`, and `NO_PROXY`/`no_proxy` (`API-04`), since JDK's `HttpClient`
 * otherwise ignores Unix/Windows proxy environment variables under JVM and GraalVM native-image.
 *
 * Falls back to [delegate] (the JVM default [ProxySelector]) when no matching proxy env var is set.
 */
@Spec("API-04")
internal class EnvProxySelector(
    private val env: Map<String, String> = System.getenv(),
    private val delegate: ProxySelector? = ProxySelector.getDefault(),
) : ProxySelector() {
    private val httpsProxy: Proxy? = parseProxyUrl(lookupEnv("HTTPS_PROXY", "https_proxy"))
    private val httpProxy: Proxy? = parseProxyUrl(lookupEnv("HTTP_PROXY", "http_proxy"))
    private val noProxyRules: List<NoProxyRule> = parseNoProxy(lookupEnv("NO_PROXY", "no_proxy"))

    override fun select(uri: URI?): List<Proxy> {
        if (uri == null) return DIRECT_ONLY
        val scheme = uri.scheme?.lowercase() ?: return DIRECT_ONLY
        val host = uri.host?.lowercase()?.trim('[', ']') ?: return DIRECT_ONLY
        val port = effectivePort(scheme, uri.port)

        val configuredProxy =
            when (scheme) {
                "https" -> httpsProxy
                "http" -> httpProxy
                else -> null
            } ?: return delegate?.select(uri) ?: DIRECT_ONLY

        if (isBypassed(host, port)) {
            return DIRECT_ONLY
        }
        return listOf(configuredProxy)
    }

    override fun connectFailed(
        uri: URI?,
        sa: SocketAddress?,
        ioe: IOException?,
    ) {
        delegate?.connectFailed(uri, sa, ioe)
    }

    private fun isBypassed(
        host: String,
        port: Int,
    ): Boolean = noProxyRules.any { rule -> rule.matches(host, port) }

    private fun lookupEnv(
        upperKey: String,
        lowerKey: String,
    ): String? = env[upperKey].nullIfBlank() ?: env[lowerKey].nullIfBlank()

    private sealed interface NoProxyRule {
        fun matches(
            host: String,
            port: Int,
        ): Boolean

        data object Wildcard : NoProxyRule {
            override fun matches(
                host: String,
                port: Int,
            ): Boolean = true
        }

        data class HostPattern(
            val normalizedHost: String,
            val requiredPort: Int?,
        ) : NoProxyRule {
            override fun matches(
                host: String,
                port: Int,
            ): Boolean {
                if (requiredPort != null && requiredPort != port) return false
                return host == normalizedHost || host.endsWith(".$normalizedHost")
            }
        }
    }

    companion object {
        private val DIRECT_ONLY: List<Proxy> = listOf(Proxy.NO_PROXY)

        fun parseProxyUrl(raw: String?): Proxy? {
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val candidate = if ("://" in trimmed) trimmed else "http://$trimmed"
            val uri = runCatching { URI(candidate) }.getOrNull() ?: return null
            val host = uri.host.nullIfBlank() ?: return null
            val scheme = uri.scheme?.lowercase() ?: "http"
            val port =
                when {
                    uri.port in 1..65535 -> uri.port
                    scheme == "https" -> 443
                    else -> 80
                }
            return Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(host, port))
        }

        private fun parseNoProxy(raw: String?): List<NoProxyRule> {
            val text = raw.nullIfBlank() ?: return emptyList()
            return text.split(',').mapNotNull { entry -> parseNoProxyEntry(entry.trim()) }
        }

        private fun parseNoProxyEntry(entry: String): NoProxyRule? {
            if (entry.isEmpty()) return null
            if (entry == "*") return NoProxyRule.Wildcard

            val (rawHost, port) = splitHostAndOptionalPort(entry)
            val cleanHost = rawHost.lowercase().trimStart('.').trim('[', ']')
            if (cleanHost.isEmpty()) return null
            return NoProxyRule.HostPattern(cleanHost, port)
        }

        private fun splitHostAndOptionalPort(entry: String): Pair<String, Int?> {
            if (entry.startsWith("[")) {
                val close = entry.indexOf(']')
                if (close < 0) return entry to null
                val host = entry.substring(1, close)
                val port = entry.substring(close + 1).removePrefix(":").toIntOrNull()
                return host to port
            }
            val firstColon = entry.indexOf(':')
            val lastColon = entry.lastIndexOf(':')
            if (firstColon > 0 && firstColon == lastColon) {
                val port = entry.substring(lastColon + 1).toIntOrNull()
                if (port != null) {
                    return entry.substring(0, lastColon) to port
                }
            }
            return entry to null
        }

        private fun effectivePort(
            scheme: String,
            rawPort: Int,
        ): Int =
            when {
                rawPort in 1..65535 -> rawPort
                scheme == "https" -> 443
                else -> 80
            }
    }
}

package io.jnkscli.jenkins

import io.jnkscli.core.model.AuthException
import io.jnkscli.core.model.Origin
import io.jnkscli.core.model.Spec
import java.net.InetAddress
import java.net.UnknownHostException

fun interface HostResolver {
    fun resolveAll(host: String): List<InetAddress>
}

val SystemHostResolver: HostResolver = HostResolver { host -> InetAddress.getAllByName(host).toList() }

/**
 * Enforces `AUTH-02` transport safety:
 * - HTTPS is always permitted.
 * - Plain HTTP is permitted ONLY when `allow_insecure_localhost: true` AND the host is a literal
 *   loopback address (`127.0.0.1`, `::1`) or `localhost` whose resolved addresses are all loopback
 *   (preventing DNS rebinding against arbitrary hostnames).
 */
@Spec("AUTH-02")
object LoopbackGuard {
    private val ALLOWED_LITERAL_LOOPBACK_HOSTS = setOf("127.0.0.1", "::1", "[::1]", "localhost")

    fun requireAllowedTransport(
        origin: Origin,
        allowInsecureLocalhost: Boolean,
        hostResolver: HostResolver = SystemHostResolver,
    ) {
        if (origin.isHttps) return

        if (!allowInsecureLocalhost) {
            throw AuthException(
                "Refusing plain HTTP connection to '${origin.canonical()}'. " +
                    "Use HTTPS, or set 'allow_insecure_localhost: true' in the profile for loopback-only local testing.",
            )
        }

        val hostLower = origin.host.lowercase()
        if (hostLower !in ALLOWED_LITERAL_LOOPBACK_HOSTS) {
            throw AuthException(
                "Refusing plain HTTP to '${origin.canonical()}': 'allow_insecure_localhost: true' only permits " +
                    "127.0.0.1, ::1, or localhost (got '${origin.host}').",
            )
        }

        val addresses =
            try {
                hostResolver.resolveAll(origin.host)
            } catch (e: UnknownHostException) {
                throw AuthException(
                    "Refusing plain HTTP to '${origin.canonical()}': unable to resolve host to verify loopback address",
                    e,
                )
            }

        if (addresses.isEmpty() || addresses.any { !it.isLoopbackAddress }) {
            val resolved = addresses.joinToString(", ", transform = InetAddress::getHostAddress).ifEmpty { "(none)" }
            throw AuthException(
                "Refusing plain HTTP to '${origin.canonical()}': host resolved to non-loopback address ($resolved). " +
                    "'allow_insecure_localhost: true' only allows loopback addresses (127.0.0.1 / ::1).",
            )
        }
    }
}

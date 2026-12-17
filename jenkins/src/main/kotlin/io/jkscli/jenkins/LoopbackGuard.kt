package io.jkscli.jenkins

import io.jkscli.core.model.AuthException
import io.jkscli.core.model.Origin
import java.net.InetAddress
import java.net.UnknownHostException

fun interface HostResolver {
    fun resolveAll(host: String): List<InetAddress>
}

val SystemHostResolver: HostResolver = HostResolver { host -> InetAddress.getAllByName(host).toList() }

/**
 * Enforces S1 transport safety:
 * - HTTPS is always permitted.
 * - Plain HTTP is permitted ONLY when `allow_insecure_localhost: true` AND every resolved IP for the
 *   target host is a loopback address (`127.0.0.1` or `::1`).
 */
object LoopbackGuard {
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
            val resolved = addresses.joinToString(", ") { it.hostAddress }.ifEmpty { "(none)" }
            throw AuthException(
                "Refusing plain HTTP to '${origin.canonical()}': host resolved to non-loopback address ($resolved). " +
                    "'allow_insecure_localhost: true' only allows loopback addresses (127.0.0.1 / ::1).",
            )
        }
    }
}

package io.jnkscli.jenkins

import io.jnkscli.core.model.Spec
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals

@Spec("API-04")
class EnvProxySelectorTest {
    @Test
    fun `selects HTTPS_PROXY and HTTP_PROXY and respects NO_PROXY rules`() {
        val selector =
            EnvProxySelector(
                env =
                    mapOf(
                        "HTTPS_PROXY" to "http://proxy.corp.internal:8443",
                        "HTTP_PROXY" to "http://proxy.corp.internal:8080",
                        "NO_PROXY" to "localhost, 127.0.0.1, .internal.local, exact.test:9000, [::1]",
                    ),
                delegate = null,
            )

        val httpsSelected = selector.select(URI("https://jenkins.example.com/whoAmI/api/json"))
        assertEquals(1, httpsSelected.size)
        assertEquals(Proxy.Type.HTTP, httpsSelected.single().type())
        val httpsAddr = httpsSelected.single().address() as InetSocketAddress
        assertEquals("proxy.corp.internal", httpsAddr.hostString)
        assertEquals(8443, httpsAddr.port)

        val httpSelected = selector.select(URI("http://jenkins.example.com/whoAmI/api/json"))
        val httpAddr = httpSelected.single().address() as InetSocketAddress
        assertEquals(8080, httpAddr.port)

        // Bypassed by NO_PROXY (exact, suffix, port-specific, IPv6 loopback)
        assertEquals(listOf(Proxy.NO_PROXY), selector.select(URI("https://localhost/whoAmI/api/json")))
        assertEquals(listOf(Proxy.NO_PROXY), selector.select(URI("http://127.0.0.1:18080/jenkins/whoAmI/api/json")))
        assertEquals(listOf(Proxy.NO_PROXY), selector.select(URI("https://ci.internal.local/api/json")))
        assertEquals(listOf(Proxy.NO_PROXY), selector.select(URI("https://exact.test:9000/api/json")))
        assertEquals(listOf(Proxy.NO_PROXY), selector.select(URI("http://[::1]:18080/api/json")))

        // Port mismatch on exact.test:9000 still uses proxy
        val nonMatchingPort = selector.select(URI("https://exact.test:9443/api/json"))
        assertEquals(Proxy.Type.HTTP, nonMatchingPort.single().type())
    }

    @Test
    fun `supports lowercase proxy env vars and wildcard NO_PROXY`() {
        val selector =
            EnvProxySelector(
                env =
                    mapOf(
                        "https_proxy" to "proxy.local:3128",
                        "no_proxy" to "*",
                    ),
                delegate = null,
            )
        assertEquals(listOf(Proxy.NO_PROXY), selector.select(URI("https://jenkins.example.com/api/json")))

        val activeLower =
            EnvProxySelector(
                env = mapOf("https_proxy" to "proxy.local:3128"),
                delegate = null,
            )
        val addr = activeLower.select(URI("https://jenkins.example.com/api/json")).single().address() as InetSocketAddress
        assertEquals("proxy.local", addr.hostString)
        assertEquals(3128, addr.port)
    }
}

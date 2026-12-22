package io.jnkscli.jenkins

import io.jnkscli.core.model.AuthException
import io.jnkscli.core.model.Origin
import io.jnkscli.core.model.RuntimeJnksException
import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

class LoopbackGuardAndTlsTest {
    @Test
    fun `allows HTTPS always and permits HTTP only for loopback when opted in`() {
        LoopbackGuard.requireAllowedTransport(
            origin = Origin.parse("https://jenkins.example.com"),
            allowInsecureLocalhost = false,
        )

        // Plain HTTP without opt-in -> AuthException (exit 11)
        assertFailsWith<AuthException> {
            LoopbackGuard.requireAllowedTransport(
                origin = Origin.parse("http://127.0.0.1:18080"),
                allowInsecureLocalhost = false,
            )
        }

        // Plain HTTP with opt-in + loopback IPv4/IPv6 -> allowed
        val loopbackResolver =
            HostResolver {
                listOf(InetAddress.getByName("127.0.0.1"), InetAddress.getByName("::1"))
            }
        LoopbackGuard.requireAllowedTransport(
            origin = Origin.parse("http://localhost:18080"),
            allowInsecureLocalhost = true,
            hostResolver = loopbackResolver,
        )

        // Plain HTTP with opt-in + non-loopback IP -> refused!
        val nonLoopbackResolver = HostResolver { listOf(InetAddress.getByName("10.0.0.5")) }
        assertFailsWith<AuthException> {
            LoopbackGuard.requireAllowedTransport(
                origin = Origin.parse("http://jenkins.internal:8080"),
                allowInsecureLocalhost = true,
                hostResolver = nonLoopbackResolver,
            )
        }

        // Mixed loopback + non-loopback -> refused!
        val mixedResolver =
            HostResolver {
                listOf(InetAddress.getByName("127.0.0.1"), InetAddress.getByName("192.168.1.50"))
            }
        assertFailsWith<AuthException> {
            LoopbackGuard.requireAllowedTransport(
                origin = Origin.parse("http://dual.local:8080"),
                allowInsecureLocalhost = true,
                hostResolver = mixedResolver,
            )
        }
    }

    @Test
    fun `tls context factory rejects missing or invalid PEM files`(
        @TempDir tempDir: Path,
    ) {
        assertFailsWith<RuntimeJnksException> {
            TlsContextFactory.buildSslContext(tempDir.resolve("missing.pem"))
        }

        val emptyPem = tempDir.resolve("empty.pem")
        Files.writeString(emptyPem, "")
        assertFailsWith<RuntimeJnksException> {
            TlsContextFactory.buildSslContext(emptyPem)
        }

        val badPem = tempDir.resolve("bad.pem")
        Files.writeString(badPem, "not a certificate")
        assertFailsWith<RuntimeJnksException> {
            TlsContextFactory.buildSslContext(badPem)
        }
    }

    @Test
    fun `tls context factory loads valid X509 PEM certificate with TLSv1_3`(
        @TempDir tempDir: Path,
    ) {
        val validPem = tempDir.resolve("test-ca.pem")
        Files.writeString(
            validPem,
            """
            -----BEGIN CERTIFICATE-----
            MIIBlzCCAT2gAwIBAgIUIGlzP1CwXJgKR6DmNols4uJgIdMwCgYIKoZIzj0EAwIw
            ITEfMB0GA1UEAwwWamtzY2xpLXRlc3QtY2EuaW52YWxpZDAeFw0yNjEyMTcxNjUy
            MThaFw0zNjEyMTQxNjUyMThaMCExHzAdBgNVBAMMFmprc2NsaS10ZXN0LWNhLmlu
            dmFsaWQwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAAQ/aDPnye3TobzmyWGmKl7C
            O3uByFeiNOvNsEe2IrctTXuLLAlTPcpmMP43n190Q8x6AD5YPyJdijkBul4dQ0OA
            o1MwUTAdBgNVHQ4EFgQU3bRk4bLm5OXKz0RaxKblvKMOJz0wHwYDVR0jBBgwFoAU
            3bRk4bLm5OXKz0RaxKblvKMOJz0wDwYDVR0TAQH/BAUwAwEB/zAKBggqhkjOPQQD
            AgNIADBFAiEA/mHRH/WpLH7CyYXHJDSe2/heyq+Gmt0dBb90OBTUjf8CIFB5lvpZ
            KhGMBY2hnRauP5yOwgVdXqY4UdyS42HVhCsu
            -----END CERTIFICATE-----
            """.trimIndent(),
        )

        val sslContext = TlsContextFactory.buildSslContext(validPem)
        assertNotNull(sslContext)
        assertEquals("TLSv1.3", sslContext.protocol)
    }
}

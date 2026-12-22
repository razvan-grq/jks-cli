package io.jnkscli.jenkins

import io.jnkscli.core.model.RuntimeJnksException
import io.jnkscli.core.model.Spec
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.inputStream
import kotlin.io.path.isRegularFile
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Builds an [SSLContext] from a custom PEM CA bundle (`tls_trust: /path/to/ca.pem`).
 *
 * Phase 0 Gate 2 finding: macOS `KeychainStore` JNI throws `UnsatisfiedLinkError` under GraalVM CE 25
 * native-image, so v1 uses bundled JDK `cacerts` by default (`null` here) and augments it with custom
 * PEM certificates when configured — allowing both corporate-CA Jenkins instances and external HTTPS
 * presigned artifact redirects (`AUTH-03`, `AUTH-04`) to validate cleanly.
 */
@Spec("AUTH-04")
object TlsContextFactory {
    fun buildSslContext(pemPath: Path): SSLContext {
        val normalized = pemPath.toAbsolutePath().normalize()
        if (!normalized.isRegularFile()) {
            throw RuntimeJnksException("TLS CA bundle not found: '$normalized'")
        }

        val pemCerts =
            try {
                normalized.inputStream().use { input ->
                    val cf = CertificateFactory.getInstance("X.509")
                    cf.generateCertificates(input).filterIsInstance<X509Certificate>()
                }
            } catch (e: IOException) {
                throw RuntimeJnksException("Failed to read TLS CA bundle '$normalized': ${e.message}", e)
            } catch (e: CertificateException) {
                throw RuntimeJnksException("Invalid X.509 PEM certificate in '$normalized': ${e.message}", e)
            }

        if (pemCerts.isEmpty()) {
            throw RuntimeJnksException("TLS CA bundle '$normalized' contains no X.509 certificates")
        }

        return try {
            val customKeyStore =
                KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                    load(null, null)
                    pemCerts.forEachIndexed { idx, cert ->
                        setCertificateEntry("jnks-ca-$idx", cert)
                    }
                }

            val customTm = firstX509TrustManager(customKeyStore)
            val defaultTm = firstX509TrustManager(null)
            val compositeTm = CompositeX509TrustManager(listOf(customTm, defaultTm))

            SSLContext.getInstance("TLSv1.3").apply {
                init(null, arrayOf<TrustManager>(compositeTm), null)
            }
        } catch (e: GeneralSecurityException) {
            throw RuntimeJnksException("Failed to initialize TLS context from '$normalized': ${e.message}", e)
        }
    }

    private fun firstX509TrustManager(keyStore: KeyStore?): X509TrustManager {
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(keyStore)
        return tmf.trustManagers.firstNotNullOfOrNull { it as? X509TrustManager }
            ?: throw RuntimeJnksException("No X509TrustManager available in JVM")
    }

    private class CompositeX509TrustManager(
        private val delegates: List<X509TrustManager>,
    ) : X509TrustManager {
        override fun checkClientTrusted(
            chain: Array<out X509Certificate>,
            authType: String,
        ) {
            checkAny { it.checkClientTrusted(chain, authType) }
        }

        override fun checkServerTrusted(
            chain: Array<out X509Certificate>,
            authType: String,
        ) {
            checkAny { it.checkServerTrusted(chain, authType) }
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> =
            buildList {
                for (tm in delegates) {
                    addAll(tm.acceptedIssuers)
                }
            }.toTypedArray()

        private fun checkAny(check: (X509TrustManager) -> Unit) {
            var lastError: CertificateException? = null
            for (tm in delegates) {
                try {
                    check(tm)
                    return
                } catch (e: CertificateException) {
                    lastError = e
                }
            }
            throw lastError ?: CertificateException("Certificate chain rejected by all trust managers")
        }
    }
}

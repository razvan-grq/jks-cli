package io.jnkscli.jenkins

import io.jnkscli.core.io.AtomicFileWriter
import io.jnkscli.core.model.JenkinsPathEncoder
import io.jnkscli.core.model.Spec
import io.jnkscli.core.text.PathNormalizer
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.file.Path

/**
 * Implements byte-exact streaming for console logs, build artifacts, and `jnks api` GET requests
 * (`IO-01`, `API-01`).
 */
@Spec("IO-01", "API-01")
internal class JenkinsStreamService(
    private val transport: JenkinsHttpTransport,
) : JenkinsStreamApi {
    override suspend fun streamConsoleTo(
        jenkinsJobPath: String,
        child: String?,
        buildNumber: Int,
        output: OutputStream,
    ): Long {
        val path = "/${JenkinsPathEncoder.buildPath(jenkinsJobPath, child, buildNumber)}/consoleText"
        val url = transport.buildUrl(path)
        return transport.executeGetStreaming(url) { response ->
            transport.copyChannelWithIdleTimeout(response.bodyAsChannel(), output, url)
        }
    }

    override suspend fun streamConsoleToFile(
        jenkinsJobPath: String,
        child: String?,
        buildNumber: Int,
        targetFile: Path,
        replaceExisting: Boolean,
    ): Long {
        val path = "/${JenkinsPathEncoder.buildPath(jenkinsJobPath, child, buildNumber)}/consoleText"
        val url = transport.buildUrl(path)
        return streamToAtomicFile(
            url = url,
            redirectPolicy = RedirectPolicy(),
            targetFile = targetFile,
            replaceExisting = replaceExisting,
        )
    }

    override suspend fun getConsoleBytes(
        jenkinsJobPath: String,
        child: String?,
        buildNumber: Int,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        streamConsoleTo(jenkinsJobPath, child, buildNumber, out)
        return out.toByteArray()
    }

    override suspend fun getConsoleText(
        jenkinsJobPath: String,
        child: String?,
        buildNumber: Int,
    ): String = getConsoleBytes(jenkinsJobPath, child, buildNumber).decodeToString()

    override suspend fun downloadArtifact(
        jenkinsJobPath: String,
        child: String?,
        buildNumber: Int,
        artifactRelativePath: String,
        targetFile: Path,
        replaceExisting: Boolean,
    ): Long {
        val encodedRelPath = encodeRelativeArtifactPath(artifactRelativePath)
        val path = "/${JenkinsPathEncoder.buildPath(jenkinsJobPath, child, buildNumber)}/artifact/$encodedRelPath"
        val url = transport.buildUrl(path)
        return streamToAtomicFile(
            url = url,
            redirectPolicy =
                RedirectPolicy(
                    scopeJobs = listOf(jenkinsJobPath),
                    allowUnrestricted = false,
                    allowCrossOrigin = true,
                ),
            targetFile = targetFile,
            replaceExisting = replaceExisting,
        )
    }

    override suspend fun streamRawApiGet(
        rawPath: String,
        queryParams: Map<String, String>,
        configuredJobPaths: Collection<String>,
        allowUnrestrictedApi: Boolean,
        output: OutputStream,
    ): RawApiStreamResult {
        val normalizedPath =
            ApiPathPolicy.validateAndNormalize(
                rawPath = rawPath,
                configuredJobPaths = configuredJobPaths,
                allowUnrestrictedApi = allowUnrestrictedApi,
            )
        val url = transport.buildUrl(normalizedPath, queryParams)
        return transport.executeGetStreaming(
            initialUrl = url,
            redirectPolicy =
                RedirectPolicy(
                    scopeJobs = configuredJobPaths,
                    allowUnrestricted = allowUnrestrictedApi,
                    allowCrossOrigin = ApiPathPolicy.isArtifactPath(normalizedPath),
                ),
        ) { response ->
            val written = transport.copyChannelWithIdleTimeout(response.bodyAsChannel(), output, url)
            RawApiStreamResult(
                statusCode = response.status.value,
                contentType = response.headers[HttpHeaders.ContentType],
                bytesWritten = written,
            )
        }
    }

    override suspend fun rawApiGetBytes(
        rawPath: String,
        queryParams: Map<String, String>,
        configuredJobPaths: Collection<String>,
        allowUnrestrictedApi: Boolean,
    ): RawApiBytesResponse {
        val out = ByteArrayOutputStream()
        val res = streamRawApiGet(rawPath, queryParams, configuredJobPaths, allowUnrestrictedApi, out)
        return RawApiBytesResponse(
            statusCode = res.statusCode,
            contentType = res.contentType,
            bytes = out.toByteArray(),
        )
    }

    override suspend fun rawApiGet(
        rawPath: String,
        queryParams: Map<String, String>,
        configuredJobPaths: Collection<String>,
        allowUnrestrictedApi: Boolean,
    ): RawApiResponse {
        val res = rawApiGetBytes(rawPath, queryParams, configuredJobPaths, allowUnrestrictedApi)
        return RawApiResponse(
            statusCode = res.statusCode,
            contentType = res.contentType,
            body = res.bytes.decodeToString(),
        )
    }

    private suspend fun streamToAtomicFile(
        url: String,
        redirectPolicy: RedirectPolicy,
        targetFile: Path,
        replaceExisting: Boolean,
    ): Long =
        transport.executeGetStreaming(url, redirectPolicy) { response ->
            AtomicFileWriter.beginStagedWrite(targetFile, replaceExisting = replaceExisting).use { staged ->
                val written = transport.copyChannelWithIdleTimeout(response.bodyAsChannel(), staged.outputStream, url)
                staged.commit()
                written
            }
        }

    private fun encodeRelativeArtifactPath(artifactRelativePath: String): String =
        buildString(artifactRelativePath.length + 16) {
            PathNormalizer.forEachSegment(artifactRelativePath) { start, end ->
                if (isNotEmpty()) append('/')
                append(JenkinsPathEncoder.encodePathSegment(artifactRelativePath.substring(start, end)))
            }
        }
}

package io.jnkscli.jenkins

import io.jnkscli.core.model.ArtifactInfo
import io.jnkscli.core.model.BuildParameter
import io.jnkscli.core.model.ChangeRequestInfo
import io.jnkscli.core.model.Origin
import io.jnkscli.core.model.ParameterDefinition
import io.jnkscli.core.model.RunSummary
import io.jnkscli.core.model.RuntimeJnksException
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.StageSummary
import io.jnkscli.core.model.TestReportSummary
import java.net.URI
import java.nio.file.Path

data class JenkinsConnectionConfig(
    val baseUrl: String,
    val user: String,
    val token: String,
    val tlsTrustPemPath: Path? = null,
    val allowInsecureLocalhost: Boolean = false,
    val requestTimeoutMillis: Long = DEFAULT_REQUEST_TIMEOUT_MILLIS,
    val idleTimeoutMillis: Long = DEFAULT_IDLE_TIMEOUT_MILLIS,
) {
    val normalizedBaseUrl: String = Origin.normalizeBaseUrl(baseUrl)
    val origin: Origin = Origin.parse(normalizedBaseUrl)
    val contextPathPrefix: String =
        URI(normalizedBaseUrl).rawPath?.trimEnd('/').orEmpty()

    override fun toString(): String =
        "JenkinsConnectionConfig(baseUrl=$normalizedBaseUrl, user=$user, token=<redacted>)"

    companion object {
        const val DEFAULT_REQUEST_TIMEOUT_MILLIS: Long = 30_000L
        const val DEFAULT_IDLE_TIMEOUT_MILLIS: Long = 30_000L
    }
}

data class RunDetails(
    val summary: RunSummary,
    val parameters: List<BuildParameter>,
    val artifacts: List<ArtifactInfo>,
    val rawJson: String,
)

data class WfApiResult(
    val stages: List<StageSummary>,
    val rawJson: String,
)

data class TestReportResult(
    val summary: TestReportSummary,
    val rawJson: String,
)

data class JobTreeItem(
    val fullName: String,
    val name: String,
    val displayName: String?,
    val url: String?,
    val builds: List<RunSummary>,
    val children: List<JobTreeItem> = emptyList(),
    val clazz: String? = null,
    val decodedName: String = name,
    val title: String? = null,
    val changeRequest: ChangeRequestInfo? = null,
)

data class JobChildSummary(
    val name: String,
    val decodedName: String,
    val displayName: String?,
    val title: String?,
    val url: String?,
    val changeRequest: ChangeRequestInfo? = null,
)

/**
 * Thrown when Jenkins accepted a build trigger (HTTP 201 or 303) but its `Location` header
 * was missing or failed bound-origin / anchored-path validation (`TRIGGER-05`).
 * The `Location` URL is NEVER followed or requested.
 */
@Spec("TRIGGER-05")
class TriggerAcceptedLocationException(
    message: String,
    val extractedQueueId: Long? = null,
    cause: Throwable? = null,
) : RuntimeJnksException(message, cause)

data class JobInspection(
    val fullName: String,
    val name: String,
    val displayName: String?,
    val url: String?,
    val isMultibranch: Boolean,
    val isFolder: Boolean = false,
    val hasBranchProperty: Boolean = false,
    val parameterDefinitions: List<ParameterDefinition> = emptyList(),
    val children: List<JobChildSummary> = emptyList(),
    val changeRequest: ChangeRequestInfo? = null,
)

data class RawApiResponse(
    val statusCode: Int,
    val contentType: String?,
    val body: String,
)

data class RawApiBytesResponse(
    val statusCode: Int,
    val contentType: String?,
    val bytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RawApiBytesResponse) return false
        return statusCode == other.statusCode &&
            contentType == other.contentType &&
            bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = statusCode
        result = 31 * result + (contentType?.hashCode() ?: 0)
        result = 31 * result + bytes.contentHashCode()
        return result
    }
}

data class RawApiStreamResult(
    val statusCode: Int,
    val contentType: String?,
    val bytesWritten: Long,
)

package io.jnkscli.core.model

import io.jnkscli.core.text.PathNormalizer

/**
 * Zero-allocation normalized logical Jenkins job path (e.g. `Platform/CI-Service-A`) (`NAMING-02`).
 *
 * Supports `/` child joining, case-insensitive normalized equality via [matches], and direct
 * conversion to Jenkins `/job/...` URL paths.
 */
@Spec("NAMING-02")
@JvmInline
value class JenkinsJobPath private constructor(
    val value: String,
) {
    val parent: JenkinsJobPath?
        get() {
            val slash = value.lastIndexOf('/')
            return if (slash > 0) JenkinsJobPath(value.substring(0, slash)) else null
        }

    val leafName: String
        get() = value.substringAfterLast('/')

    operator fun div(child: String): JenkinsJobPath {
        val cleanChild = PathNormalizer.normalizeSlashes(child, trimSegments = true)
        return when {
            value.isEmpty() -> JenkinsJobPath(cleanChild)
            cleanChild.isEmpty() -> this
            else -> JenkinsJobPath("$value/$cleanChild")
        }
    }

    infix fun matches(other: String): Boolean =
        value.equals(PathNormalizer.normalizeSlashes(other, trimSegments = true), ignoreCase = true)

    infix fun matches(other: JenkinsJobPath): Boolean =
        value.equals(other.value, ignoreCase = true)

    fun toApiUrlPath(child: String? = null): String = JenkinsPathEncoder.jobPath(value, child)

    fun toBuildUrlPath(
        buildNumber: Int,
        child: String? = null,
    ): String = JenkinsPathEncoder.buildPath(value, child, buildNumber)

    override fun toString(): String = value

    companion object {
        fun of(raw: String): JenkinsJobPath =
            JenkinsJobPath(PathNormalizer.normalizeSlashes(raw, trimSegments = true))
    }
}

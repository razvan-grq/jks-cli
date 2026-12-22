package io.jnkscli.core.model

/**
 * Shared domain contract for user-facing Jenkins references ([Target] and [RunId]) (`NAMING-01`).
 */
@Spec("NAMING-01", "CONFIG-02")
sealed interface JobReference {
    val profile: String?
    val job: String?
    val child: String?

    fun canonical(): String

    fun withoutProfile(): JobReference
}

/**
 * Lightweight configured-job descriptor shared across bounded contexts (`:core:config`, `:jenkins`, `:cli`)
 * without coupling `:jenkins` to `:core:config`.
 */
@Spec("CONFIG-03", "NAMING-02")
data class ConfiguredJobRef(
    val alias: String,
    val path: String,
)

/**
 * Port for looking up configured jobs by alias or Jenkins path across bounded contexts (`CONFIG-03`).
 */
@Spec("CONFIG-03")
interface ConfiguredJobLookup {
    fun configuredJobRefs(): List<ConfiguredJobRef>

    fun aliasForJobPath(jobPath: String): String

    fun fullPathForJobRef(jobRef: String): String
}

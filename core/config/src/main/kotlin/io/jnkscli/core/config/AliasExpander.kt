package io.jnkscli.core.config

import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.UsageException

data class AliasDescriptor(
    val name: String,
    val source: AliasSource,
    val jobAlias: String? = null,
    val rawParams: Map<String, String>,
    val expandedParams: Map<String, String>,
)

data class ParamAliasDescriptor(
    val shortName: String,
    val targetParam: String,
    val source: AliasSource,
    val jobAlias: String,
)

/**
 * Deterministic alias and parameter expansion shared identically by `alias show`,
 * `run start --dry-run`, and real `run start` (`TRIGGER-02`).
 *
 * Precedence:
 * 1. `-a/--alias` bundles in CLI order (job aliases > profile aliases > `config.yaml` aliases;
 *    `<name>.aliases.yaml` > inline `profiles/<name>.yaml`; later `-a` > earlier `-a`).
 * 2. Explicit `-p/--param key=value` overrides (later `-p` > earlier `-p`).
 * 3. Keys resolved through the target job's `param_aliases` (unmapped keys stay as-is).
 */
@Spec("TRIGGER-02")
object AliasExpander {
    fun parseParamSpecs(rawSpecs: List<String>): List<Pair<String, String>> =
        rawSpecs.map { spec ->
            val eqIdx = spec.indexOf('=')
            if (eqIdx <= 0) {
                // AUTH-01 / TRIGGER-02: never echo raw -p argument on parse error in case it carries a secret value.
                throw UsageException("Invalid -p/--param argument: expected KEY=VALUE")
            }
            val key = spec.substring(0, eqIdx).trim()
            if (key.isEmpty()) {
                throw UsageException("Invalid -p/--param argument: parameter name before '=' cannot be blank")
            }
            key to spec.substring(eqIdx + 1)
        }

    fun listAliases(
        profile: ResolvedProfileConfig,
        job: ResolvedJobConfig? = null,
    ): List<AliasDescriptor> {
        val paramAliases = job?.paramAliases.orEmpty()
        val result =
            buildMap {
                putAll(buildDescriptors(profile.aliases, profile.aliasSources, AliasSource.PROFILE, null, paramAliases))
                if (job != null) {
                    putAll(buildDescriptors(job.aliases, job.aliasSources, AliasSource.JOB, job.alias, paramAliases))
                } else {
                    // TRIGGER-02: when no job filter is given, also expose per-job aliases scoped by job alias.
                    for (configuredJob in profile.jobs.values.sortedBy(ResolvedJobConfig::alias)) {
                        val scoped =
                            buildDescriptors(
                                configuredJob.aliases,
                                configuredJob.aliasSources,
                                AliasSource.JOB,
                                configuredJob.alias,
                                configuredJob.paramAliases,
                                keyPrefix = "${configuredJob.alias}:",
                            )
                        putAll(scoped)
                    }
                }
            }
        return result.values.sortedWith(compareBy<AliasDescriptor> { it.name }.thenBy { it.jobAlias ?: "" })
    }

    private fun buildDescriptors(
        aliases: Map<String, Map<String, String>>,
        sources: Map<String, AliasSource>,
        defaultSource: AliasSource,
        jobAlias: String?,
        paramAliases: Map<String, String>,
        keyPrefix: String = "",
    ): Map<String, AliasDescriptor> =
        aliases.entries.associate { (name, rawParams) ->
            "$keyPrefix$name" to
                AliasDescriptor(
                    name = name,
                    source = sources[name] ?: defaultSource,
                    jobAlias = jobAlias,
                    rawParams = rawParams,
                    expandedParams = resolveKeys(rawParams, paramAliases),
                )
        }

    fun listParamAliases(
        profile: ResolvedProfileConfig,
        job: ResolvedJobConfig? = null,
    ): List<ParamAliasDescriptor> {
        val targetJobs = if (job != null) listOf(job) else profile.jobs.values.sortedBy(ResolvedJobConfig::alias)
        return targetJobs.flatMap { j ->
            j.paramAliases.entries.sortedBy { it.key }.map { (shortName, targetParam) ->
                ParamAliasDescriptor(
                    shortName = shortName,
                    targetParam = targetParam,
                    source = j.paramAliasSources[shortName] ?: AliasSource.JOB,
                    jobAlias = j.alias,
                )
            }
        }
    }

    fun resolveAlias(
        profile: ResolvedProfileConfig,
        job: ResolvedJobConfig? = null,
        aliasName: String,
    ): AliasDescriptor {
        val paramAliases = job?.paramAliases.orEmpty()
        val jobBundle = job?.aliases?.get(aliasName)
        if (jobBundle != null) {
            return AliasDescriptor(
                name = aliasName,
                source = job.aliasSources[aliasName] ?: AliasSource.JOB,
                jobAlias = job.alias,
                rawParams = jobBundle,
                expandedParams = resolveKeys(jobBundle, paramAliases),
            )
        }
        val profileBundle = profile.aliases[aliasName]
        if (profileBundle != null) {
            return AliasDescriptor(
                name = aliasName,
                source = profile.aliasSources[aliasName] ?: AliasSource.PROFILE,
                jobAlias = null,
                rawParams = profileBundle,
                expandedParams = resolveKeys(profileBundle, paramAliases),
            )
        }
        val available = listAliases(profile, job).joinToString(", ", transform = AliasDescriptor::name).ifEmpty { "(none)" }
        val scope = if (job != null) "job '${job.alias}' or profile '${profile.name}'" else "profile '${profile.name}'"
        throw UsageException("Unknown alias '$aliasName' for $scope. Available aliases: $available")
    }

    fun expand(
        profile: ResolvedProfileConfig,
        job: ResolvedJobConfig? = null,
        aliases: List<String> = emptyList(),
        explicitParams: List<Pair<String, String>> = emptyList(),
    ): Map<String, String> {
        val paramAliases = job?.paramAliases.orEmpty()
        return buildMap {
            // TRIGGER-02: expand aliases in order, resolving param_aliases at each write so later overrides win cleanly
            // even when mixing canonical names and param aliases.
            for (aliasName in aliases) {
                val descriptor = resolveAlias(profile, job, aliasName)
                for ((k, v) in descriptor.rawParams) {
                    put(paramAliases[k] ?: k, v)
                }
            }
            for ((k, v) in explicitParams) {
                put(paramAliases[k] ?: k, v)
            }
        }
    }

    private fun resolveKeys(
        rawParams: Map<String, String>,
        paramAliases: Map<String, String>,
    ): Map<String, String> = rawParams.mapKeys { (k, _) -> paramAliases[k] ?: k }
}

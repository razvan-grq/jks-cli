package io.jkscli.core.config

import io.jkscli.core.model.Spec
import io.jkscli.core.model.UsageException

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
        val result = LinkedHashMap<String, AliasDescriptor>()
        val paramAliases = job?.paramAliases.orEmpty()

        for ((name, rawParams) in profile.aliases) {
            val source = profile.aliasSources[name] ?: AliasSource.PROFILE
            result[name] =
                AliasDescriptor(
                    name = name,
                    source = source,
                    jobAlias = null,
                    rawParams = rawParams,
                    expandedParams = resolveKeys(rawParams, paramAliases),
                )
        }
        if (job != null) {
            for ((name, rawParams) in job.aliases) {
                val source = job.aliasSources[name] ?: AliasSource.JOB
                result[name] =
                    AliasDescriptor(
                        name = name,
                        source = source,
                        jobAlias = job.alias,
                        rawParams = rawParams,
                        expandedParams = resolveKeys(rawParams, paramAliases),
                    )
            }
        } else {
            // TRIGGER-02: when no job filter is given, also expose per-job aliases scoped by job alias.
            for (configuredJob in profile.jobs.values.sortedBy { it.alias }) {
                for ((name, rawParams) in configuredJob.aliases) {
                    val source = configuredJob.aliasSources[name] ?: AliasSource.JOB
                    val key = "${configuredJob.alias}:$name"
                    result[key] =
                        AliasDescriptor(
                            name = name,
                            source = source,
                            jobAlias = configuredJob.alias,
                            rawParams = rawParams,
                            expandedParams = resolveKeys(rawParams, configuredJob.paramAliases),
                        )
                }
            }
        }
        return result.values.sortedWith(compareBy<AliasDescriptor> { it.name }.thenBy { it.jobAlias ?: "" })
    }

    fun listParamAliases(
        profile: ResolvedProfileConfig,
        job: ResolvedJobConfig? = null,
    ): List<ParamAliasDescriptor> {
        val targetJobs = if (job != null) listOf(job) else profile.jobs.values.sortedBy { it.alias }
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
        val available = listAliases(profile, job).joinToString(", ") { it.name }.ifEmpty { "(none)" }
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
        val resolved = LinkedHashMap<String, String>()

        // TRIGGER-02: expand aliases in order, resolving param_aliases at each write so later overrides win cleanly
        // even when mixing canonical names and param aliases.
        for (aliasName in aliases) {
            val descriptor = resolveAlias(profile, job, aliasName)
            for ((k, v) in descriptor.rawParams) {
                resolved[paramAliases[k] ?: k] = v
            }
        }
        for ((k, v) in explicitParams) {
            resolved[paramAliases[k] ?: k] = v
        }
        return resolved
    }

    private fun resolveKeys(
        rawParams: Map<String, String>,
        paramAliases: Map<String, String>,
    ): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for ((k, v) in rawParams) {
            out[paramAliases[k] ?: k] = v
        }
        return out
    }
}

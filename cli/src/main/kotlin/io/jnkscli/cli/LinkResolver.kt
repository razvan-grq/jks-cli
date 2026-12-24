package io.jnkscli.cli

import io.jnkscli.core.config.ResolvedProfileConfig
import io.jnkscli.core.model.JenkinsLink
import io.jnkscli.core.model.LinkedBuild
import io.jnkscli.core.model.RunId
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.Target
import io.jnkscli.core.model.UsageException
import io.jnkscli.core.model.requireNotNullUsage

/**
 * Turns links copied from Jenkins into the run IDs and targets the commands work with (`NAMING-04`).
 * [profile] is the one already chosen for the command; a link never switches it.
 */
@Spec("NAMING-04")
internal class LinkResolver(
    private val profile: ResolvedProfileConfig,
    private val allProfiles: () -> Collection<ResolvedProfileConfig>,
) {
    fun run(raw: String): RunId {
        val link = read(raw)
        val target = profile.targetFor(link.jobPath)
        return when (val build = link.build) {
            is LinkedBuild.Number -> target.build(build)
            is LinkedBuild.Moving -> throw movingBuild(build, target)
            null ->
                throw UsageException(
                    "This link points to the job '${target.format()}', not to one build. List its builds with: ${listCommand(target)}",
                )
        }
    }

    /** The linked job, narrowed to [branch] when the link itself does not name one. */
    fun job(
        raw: String,
        branch: String?,
    ): Target {
        val link = read(raw)
        val target = profile.targetFor(link.jobPath)
        when (val build = link.build) {
            is LinkedBuild.Number ->
                throw UsageException(
                    "This link points to one build, but a job is needed. For its job, use: ${jobOptions(target)}. " +
                        "To look at the build, run: jnks run view '${target.build(build).canonical()}'",
                )
            is LinkedBuild.Moving -> throw movingBuild(build, target)
            null -> Unit
        }
        if (branch == null) return target
        if (target.child != null) {
            throw UsageException("This link already names the branch '${target.child}'. Leave out -b/--branch.")
        }
        return target.copy(child = branch)
    }

    private fun read(raw: String): JenkinsLink = JenkinsLink.parseOrNull(raw, profile.url) ?: throw wrongJenkins(raw)

    private fun movingBuild(
        build: LinkedBuild.Moving,
        target: Target,
    ) = UsageException(
        "'${build.name}' means a different build over time, so jnks does not follow it. " +
            "Pick a build number from: ${listCommand(target)}",
    )

    private fun listCommand(target: Target): String = "jnks run list ${jobOptions(target)}"

    private fun jobOptions(target: Target): String = "-j '${target.requireJob()}'" + target.child?.let { " -b '$it'" }.orEmpty()

    private fun wrongJenkins(raw: String): UsageException {
        val origin = JenkinsLink.originOf(raw).canonical()
        val owners = allProfiles().filter { JenkinsLink.parseOrNull(raw, it.url) != null }.map { it.name }.sorted()
        return UsageException(
            when {
                owners.size == 1 ->
                    "This link belongs to profile '${owners.single()}', but the active profile is '${profile.name}'. " +
                        "Add '-P ${owners.single()}' to use it once, or change the default with: jnks profile use ${owners.single()}"
                owners.isNotEmpty() ->
                    "This link matches the profiles ${owners.joinToString(", ") { "'$it'" }}, but the active profile is " +
                        "'${profile.name}'. Pick one with -P."
                raw.trim().startsWith("${profile.url}/", ignoreCase = true) ->
                    "This link does not point to a job or build."
                else ->
                    "No profile is set up for this link on '$origin'. The active profile '${profile.name}' uses '${profile.url}'. " +
                        "Add a profile with: jnks init"
            },
        )
    }

    private fun Target.build(number: LinkedBuild.Number) = RunId(job = requireJob(), child = child, ref = number.ref)

    private fun Target.requireJob(): String = requireNotNullUsage(job) { "This link does not name a job." }
}

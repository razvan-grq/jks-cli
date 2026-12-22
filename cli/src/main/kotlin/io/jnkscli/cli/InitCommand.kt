package io.jnkscli.cli

import io.jnkscli.core.config.ConfigLoader
import io.jnkscli.core.config.ContextResolver
import io.jnkscli.core.config.JobConfigYaml
import io.jnkscli.core.config.ProfileConfigYaml
import io.jnkscli.core.config.ResolvedProfileConfig
import io.jnkscli.core.config.SafetyMerger
import io.jnkscli.core.model.AuthException
import io.jnkscli.core.model.CredentialBackend
import io.jnkscli.core.model.GitContext
import io.jnkscli.core.model.IdentifierRules
import io.jnkscli.core.model.JenkinsJobPath
import io.jnkscli.core.model.JenkinsJobUrlParser
import io.jnkscli.core.model.RunSummary
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.UsageException
import io.jnkscli.core.model.requireUsage
import io.jnkscli.core.text.nullIfBlank
import io.jnkscli.jenkins.JenkinsClient
import io.jnkscli.jenkins.JobTreeItem
import kotlinx.coroutines.runBlocking

private data class InitSessionProfile(
    val profile: ResolvedProfileConfig,
    val loggedInDuringWizard: Boolean,
    val openedClient: JenkinsClient? = null,
)

private data class InitMappingProposal(
    val alias: String,
    val jobPath: JenkinsJobPath,
    val repoMatch: String?,
    val existingTriggerable: Boolean?,
    val isAliasOverwrite: Boolean,
)

/**
 * Interactive single-repository / single-job setup wizard (`CONFIG-07`).
 * Available in both read-only and full editions; refuses non-interactive runs immediately with exit `10`.
 */
@Spec("CONFIG-07", "AUTH-05", "AUTH-08", "CONFIG-01", "CONFIG-04", "CONFIG-05", "TRIGGER-07")
class InitCommand : JnksSubcommand(name = "init") {
    override fun run() {
        val ctx = effectiveContext()
        requireUsage(ctx.deps.isStdinTty()) {
            "jnks init requires an interactive terminal. Configure profiles under '${ctx.configDir().resolve("profiles")}' " +
                "or run 'jnks auth login -P <name>'."
        }

        val session = resolveOrAuthenticateProfile(ctx)
        try {
            runWizardWithSession(ctx, session)
        } catch (e: SetupCancelledException) {
            throw UsageException(buildCancelledMessage(session, e.message ?: "Setup cancelled (end of input)."))
        } finally {
            session.openedClient?.close()
        }
    }

    private fun runWizardWithSession(
        ctx: CliContext,
        session: InitSessionProfile,
    ) {
        val profile = session.profile
        val jobPath = promptAndValidateJobPath(ctx, profile)
        val tree = readSingleJob(ctx, session, jobPath)
        val canonicalPath = JenkinsJobPath.of(tree.fullName)
        val gitContext = ctx.gitContext()

        val currentYaml = ConfigLoader.readProfileYaml(ctx.configDir(), profile.name)
        val proposal =
            promptMappingProposal(ctx, currentYaml, canonicalPath, gitContext) ?: run {
                printCancelled(session)
                return
            }

        if (isIdenticalMapping(currentYaml, proposal)) {
            echo("Job '${proposal.alias}' is already mapped to '${proposal.jobPath.value}'. No changes needed.")
            printSummary(profile, proposal, tree, gitContext)
            return
        }

        if (!confirmSave(ctx, profile, proposal)) {
            printCancelled(session)
            return
        }

        val savedFile =
            ConfigLoader.upsertJobMapping(
                configDir = ctx.configDir(),
                profileName = profile.name,
                alias = proposal.alias,
                jobPath = proposal.jobPath.value,
                repoMatch = proposal.repoMatch,
            )
        echo("Saved mapping '${proposal.alias}' in $savedFile.")
        printSummary(profile, proposal, tree, gitContext)
    }

    private fun resolveOrAuthenticateProfile(ctx: CliContext): InitSessionProfile {
        val explicitName = ctx.global.profile ?: ctx.env()[ContextResolver.PROFILE_ENV].nullIfBlank()
        val defaultName = ConfigLoader.readDefaultProfile(ctx.configDir())
        // CONFIG-02: when `-P`/`JNKS_PROFILE` is explicit, only touch that profile file.
        val targetName =
            if (explicitName != null) {
                IdentifierRules.validateProfileName(explicitName)
            } else {
                selectProfileInteractively(ctx, defaultName)
            }

        val existingProfile =
            if (ConfigLoader.hasProfileFile(ctx.configDir(), targetName)) {
                ConfigLoader.loadProfile(ctx.configDir(), targetName)
            } else {
                null
            }
        if (existingProfile != null) {
            val reusableClient = tryOpenAuthenticatedClient(ctx, existingProfile)
            if (reusableClient != null) {
                echo("Using profile '${existingProfile.name}' (${existingProfile.url}).")
                return InitSessionProfile(
                    profile = existingProfile,
                    loggedInDuringWizard = false,
                    openedClient = reusableClient,
                )
            }
        }

        // CONFIG-07: explain any default_profile change before running interactive login.
        if (defaultName == null) {
            echo("Note: no default_profile is set yet; successful login will set '$targetName' as your default profile.")
        }
        val outcome = executeInteractiveLogin(ctx, targetName, storeOption = null) { msg -> echo(msg, err = true) }
        echo("Logged in as '${TerminalSanitizer.sanitizeCell(outcome.resolvedUser)}' on profile '${outcome.profileName}'.")
        return InitSessionProfile(profile = outcome.profile, loggedInDuringWizard = true)
    }

    private fun selectProfileInteractively(
        ctx: CliContext,
        defaultName: String?,
    ): String {
        val profileNames = ConfigLoader.listProfileNames(ctx.configDir())
        if (profileNames.isEmpty()) {
            echo("No profiles configured yet. Let's create one.")
            val entered = promptLine(ctx, "Profile name [work]: ")
            return IdentifierRules.validateProfileName(entered.ifEmpty { "work" })
        }
        val suggested = defaultName?.takeIf(profileNames::contains) ?: profileNames.first()
        echo("Effective profile: '$suggested'")
        val available = profileNames.joinToString(", ")
        val entered = promptLine(ctx, "Profile name to use or create [$suggested] (existing: $available): ")
        return IdentifierRules.validateProfileName(entered.ifEmpty { suggested })
    }

    private fun tryOpenAuthenticatedClient(
        ctx: CliContext,
        profile: ResolvedProfileConfig,
    ): JenkinsClient? {
        val client =
            try {
                ctx.openClient(profile)
            } catch (e: AuthException) {
                if (isTokenCommand(profile)) throw e
                return null
            }
        return verifyOpenedClient(client, profile)
    }

    private fun verifyOpenedClient(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
    ): JenkinsClient? =
        try {
            if (runBlocking { client.whoAmI() }.authenticated) {
                client
            } else {
                client.close()
                if (isTokenCommand(profile)) throw rejectedTokenCommandAuth(profile)
                null
            }
        } catch (e: AuthException) {
            client.close()
            if (isTokenCommand(profile)) throw e
            null
        } catch (e: Throwable) {
            client.close()
            throw e
        }

    private fun isTokenCommand(profile: ResolvedProfileConfig): Boolean =
        profile.credentialBackend is CredentialBackend.TokenCommand

    private fun rejectedTokenCommandAuth(profile: ResolvedProfileConfig): AuthException =
        AuthException(
            "Profile '${profile.name}' uses 'token_cmd', which returned credentials rejected by '${profile.url}'. " +
                "Verify the token command and retry 'jnks init -P ${profile.name}'.",
        )

    private fun promptAndValidateJobPath(
        ctx: CliContext,
        profile: ResolvedProfileConfig,
    ): JenkinsJobPath {
        val raw =
            promptLine(ctx, "Jenkins job URL or path (e.g. ${profile.url}/job/Platform/job/Service-A): ")
        return JenkinsJobUrlParser.parseForProfile(raw, profile.url)
    }

    private fun readSingleJob(
        ctx: CliContext,
        session: InitSessionProfile,
        jobPath: JenkinsJobPath,
    ): JobTreeItem {
        val profile = session.profile
        val ownsClient = session.openedClient == null
        val client = session.openedClient ?: ctx.openClient(profile)
        val tree =
            try {
                runBlocking {
                    client.getJobTree(
                        jenkinsPath = jobPath.value,
                        buildsPerJob = RECENT_RUNS_LIMIT,
                        profileName = profile.name,
                    )
                }
            } finally {
                if (ownsClient) client.close()
            }
        if (isPlainFolder(tree)) {
            throw UsageException(
                "'${TerminalSanitizer.sanitizeCell(tree.fullName)}' is a Jenkins folder, not a job or multibranch project. " +
                    "Paste the URL of a single job or multibranch project inside it.",
            )
        }
        val kind =
            if (isMultibranch(tree)) {
                "multibranch project (${tree.children.size} branches/children)"
            } else {
                "job"
            }
        echo("Resolved $kind: ${TerminalSanitizer.sanitizeCell(tree.fullName)}")
        return tree
    }

    private fun promptMappingProposal(
        ctx: CliContext,
        currentYaml: ProfileConfigYaml,
        canonicalPath: JenkinsJobPath,
        gitContext: GitContext?,
    ): InitMappingProposal? {
        val suggestedAlias = JenkinsJobUrlParser.suggestAlias(canonicalPath)
        val rawAlias = promptLine(ctx, "Short job alias [$suggestedAlias]: ")
        val alias = IdentifierRules.validateJobAlias(rawAlias.ifEmpty { suggestedAlias })

        val repoMatch = promptRepoMatch(ctx, gitContext)
        val existingByAlias = currentYaml.jobs[alias]
        val existingBySamePath =
            currentYaml.jobs.entries.firstOrNull { (key, cfg) ->
                key != alias && (JenkinsJobPath.of(cfg.path) matches canonicalPath)
            }

        val safeCanonical = TerminalSanitizer.sanitizeCell(canonicalPath.value)
        var isAliasOverwrite = false
        if (existingByAlias != null && !matchesMapping(existingByAlias, canonicalPath, repoMatch)) {
            isAliasOverwrite = true
            val safeExistingPath = TerminalSanitizer.sanitizeCell(existingByAlias.path)
            val safeExistingRepo = existingByAlias.repoMatch?.let(TerminalSanitizer::sanitizeCell) ?: "none"
            echo("Warning: alias '$alias' already maps to '$safeExistingPath' (repo_match=$safeExistingRepo). Overwriting keeps triggerable=${existingByAlias.triggerable}.")
        }
        if (existingBySamePath != null) {
            echo("Warning: job '$safeCanonical' is already mapped under alias '${existingBySamePath.key}'.")
            if (!isAliasOverwrite && !confirm(ctx, "Add another alias '$alias' for the same job? [y/N]: ", defaultYes = false)) {
                return null
            }
        }

        return InitMappingProposal(
            alias = alias,
            jobPath = canonicalPath,
            repoMatch = repoMatch,
            existingTriggerable = existingByAlias?.triggerable,
            isAliasOverwrite = isAliasOverwrite,
        )
    }

    private fun promptRepoMatch(
        ctx: CliContext,
        gitContext: GitContext?,
    ): String? {
        val remoteUrl = gitContext?.normalizedRemoteUrl ?: return null
        val defaultGlob = if ('/' in remoteUrl) "*/${remoteUrl.substringAfterLast('/')}" else remoteUrl
        echo("Detected git repository: ${TerminalSanitizer.sanitizeCell(remoteUrl)}")
        if (!confirm(ctx, "Associate this repository using repo_match [$defaultGlob]? [Y/n]: ", defaultYes = true)) {
            return null
        }
        val override = promptLine(ctx, "repo_match glob [$defaultGlob]: ")
        return override.ifEmpty { defaultGlob }
    }

    private fun isIdenticalMapping(
        currentYaml: ProfileConfigYaml,
        proposal: InitMappingProposal,
    ): Boolean {
        val existing = currentYaml.jobs[proposal.alias] ?: return false
        return matchesMapping(existing, proposal.jobPath, proposal.repoMatch)
    }

    private fun matchesMapping(
        existing: JobConfigYaml,
        path: JenkinsJobPath,
        repoMatch: String?,
    ): Boolean = (JenkinsJobPath.of(existing.path) matches path) && existing.repoMatch == repoMatch

    private fun confirmSave(
        ctx: CliContext,
        profile: ResolvedProfileConfig,
        proposal: InitMappingProposal,
    ): Boolean {
        val profileFile = ctx.configDir().toAbsolutePath().normalize().resolve("profiles").resolve("${profile.name}.yaml")
        val triggerableLine =
            if (proposal.existingTriggerable != null) {
                "${proposal.existingTriggerable} (unchanged)"
            } else {
                "false (explicit safe default)"
            }
        val safePath = TerminalSanitizer.sanitizeCell(proposal.jobPath.value)
        val safeRepoMatch = proposal.repoMatch?.let(TerminalSanitizer::sanitizeCell) ?: "(none)"
        echo("")
        echo("Preview:")
        echo("  File:        $profileFile")
        echo("  Profile:     ${profile.name} (${profile.url})")
        echo("  Alias:       ${proposal.alias}")
        echo("  Path:        $safePath")
        echo("  repo_match:  $safeRepoMatch")
        echo("  triggerable: $triggerableLine")
        val prompt = if (proposal.isAliasOverwrite) "Overwrite existing mapping? [y/N]: " else "Save this mapping? [Y/n]: "
        return confirm(ctx, prompt, defaultYes = !proposal.isAliasOverwrite)
    }

    private fun printCancelled(session: InitSessionProfile) {
        echo(buildCancelledMessage(session, "Setup cancelled; job mappings unchanged."))
    }

    private fun buildCancelledMessage(
        session: InitSessionProfile,
        prefix: String,
    ): String {
        val loginNote =
            if (session.loggedInDuringWizard) {
                " Completed login for '${session.profile.name}' remains saved."
            } else {
                ""
            }
        return "$prefix$loginNote"
    }

    private fun printSummary(
        profile: ResolvedProfileConfig,
        proposal: InitMappingProposal,
        tree: JobTreeItem,
        gitContext: GitContext?,
    ) {
        val allBuilds =
            (tree.builds + tree.children.flatMap(JobTreeItem::builds))
                .let(RunDiscovery::sortNewestFirst)
                .take(RECENT_RUNS_LIMIT)
        if (allBuilds.isEmpty()) {
            echo("No builds found yet for '${proposal.alias}'.")
        } else {
            echo("")
            echo("Recent runs:")
            allBuilds.forEach { run -> echo("  ${formatCompactRun(run)}") }
        }

        val currentBranch = gitContext?.localBranch
        if (isMultibranch(tree) && currentBranch != null && !hasBuildsForBranch(tree, currentBranch)) {
            echo("No builds found for branch '${TerminalSanitizer.sanitizeCell(currentBranch)}'. List all branches with:")
            echo("  jnks run list -P ${profile.name} -j ${proposal.alias} --all")
        }

        val repeatCommand = resolveRepeatCommand(profile, proposal, gitContext)
        echo("")
        echo("Repeat anytime with: $repeatCommand")
    }

    private fun hasBuildsForBranch(
        tree: JobTreeItem,
        branch: String,
    ): Boolean =
        tree.children.any { child ->
            val cr = child.changeRequest
            val matchesBranch = child.decodedName == branch || (cr != null && !cr.isFork && cr.sourceBranch == branch)
            matchesBranch && child.builds.isNotEmpty()
        }

    private fun resolveRepeatCommand(
        profile: ResolvedProfileConfig,
        proposal: InitMappingProposal,
        gitContext: GitContext?,
    ): String {
        val remoteUrl = gitContext?.normalizedRemoteUrl
        val repoMatchesCurrent =
            proposal.repoMatch != null &&
                remoteUrl != null &&
                SafetyMerger.matchesGlob(proposal.repoMatch, remoteUrl, ignoreCase = true)
        return if (repoMatchesCurrent) "jnks run list" else "jnks run list -P ${profile.name} -j ${proposal.alias}"
    }

    private fun isMultibranch(tree: JobTreeItem): Boolean =
        tree.clazz?.contains("MultiBranch", ignoreCase = true) == true

    private fun isPlainFolder(tree: JobTreeItem): Boolean =
        tree.clazz?.contains("Folder", ignoreCase = true) == true && !isMultibranch(tree)

    private fun formatCompactRun(run: RunSummary): String {
        val dur = DurationParser.formatMillis(run.durationMillis)
        return "${TerminalSanitizer.sanitizeCell(run.runId)}  ${run.status.wireName}  $dur"
    }

    private fun promptLine(
        ctx: CliContext,
        prompt: String,
    ): String =
        ctx.deps.lineReader(prompt)?.trim()
            ?: throw SetupCancelledException("Setup cancelled (end of input).")

    private fun confirm(
        ctx: CliContext,
        prompt: String,
        defaultYes: Boolean,
    ): Boolean {
        val answer = promptLine(ctx, prompt).lowercase()
        return when {
            answer.isEmpty() -> defaultYes
            answer == "y" || answer == "yes" -> true
            answer == "n" || answer == "no" -> false
            else -> throw UsageException("Expected 'y' or 'n', got '${TerminalSanitizer.sanitizeCell(answer)}'")
        }
    }

    private class SetupCancelledException(
        message: String,
    ) : RuntimeException(message)

    private companion object {
        const val RECENT_RUNS_LIMIT: Int = 5
    }
}

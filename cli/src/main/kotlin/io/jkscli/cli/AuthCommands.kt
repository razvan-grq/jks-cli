package io.jkscli.cli

import com.github.ajalt.clikt.core.NoOpCliktCommand
import com.github.ajalt.clikt.core.subcommands
import io.jkscli.core.config.ConfigLoader
import io.jkscli.core.config.ProfileConfigYaml
import io.jkscli.core.config.ResolvedProfileConfig
import io.jkscli.core.io.JsonCodec
import io.jkscli.core.model.AuthException
import io.jkscli.core.model.Credential
import io.jkscli.core.model.IdentifierRules
import io.jkscli.core.model.Origin
import io.jkscli.core.model.Spec
import io.jkscli.core.model.UsageException
import io.jkscli.jenkins.JenkinsConnectionConfig
import kotlinx.coroutines.runBlocking
import java.nio.file.Path

class AuthCommand : NoOpCliktCommand(name = "auth") {
    init {
        subcommands(
            AuthLoginCommand(),
            AuthStatusCommand(),
            AuthLogoutCommand(),
        )
    }
}

@Spec("AUTH-05", "AUTH-01")
class AuthLoginCommand : JksSubcommand(name = "login") {
    override fun run() {
        val ctx = effectiveContext()
        val configDir = ctx.configDir()
        val store = ctx.credentialStore()

        // AUTH-01: guard credentials location BEFORE prompting for any secret.
        store.verifySafeForLogin(ctx.deps.processRunner)

        val existingProfileNames = ConfigLoader.listProfileNames(configDir)
        val profileName = resolveLoginProfileName(ctx, existingProfileNames)
        IdentifierRules.validateProfileName(profileName)

        val (pendingProfileYaml, resolvedProfile) = loadOrPromptProfile(ctx, configDir, profileName, existingProfileNames)
        val token = promptApiToken(ctx, resolvedProfile, store.credentialsPath)
        val whoAmI = verifyCredentials(ctx, resolvedProfile, token)

        // AUTH-05: persist newly created profile + default only AFTER authentication succeeds.
        if (pendingProfileYaml != null) {
            ConfigLoader.saveProfile(configDir, profileName, pendingProfileYaml)
        }
        if (ConfigLoader.readDefaultProfile(configDir) == null) {
            ConfigLoader.setDefaultProfile(configDir, profileName)
        }
        store.save(profileName, Credential(origin = resolvedProfile.origin, token = token))

        renderLoginSuccess(ctx, profileName, resolvedProfile, whoAmI.name, store.credentialsPath)
    }

    private fun loadOrPromptProfile(
        ctx: CliContext,
        configDir: Path,
        profileName: String,
        existingProfileNames: List<String>,
    ): Pair<ProfileConfigYaml?, ResolvedProfileConfig> =
        if (profileName !in existingProfileNames) {
            promptNewProfile(ctx, profileName)
        } else {
            null to ConfigLoader.loadProfile(configDir, profileName)
        }

    private fun promptApiToken(
        ctx: CliContext,
        resolvedProfile: ResolvedProfileConfig,
        credentialsPath: Path,
    ): String {
        // Phase 0 #2: verified on Jenkins 2.580.3 LTS (`/me/configure` returns 404).
        echo("Create or copy an API token at: ${resolvedProfile.url}/me/security/", err = true)

        // Phase 0 Gate 1 finding #2: read hidden token via JDK System.console().readPassword().
        val rawToken =
            ctx.deps.passwordReader("API token for '${resolvedProfile.user}' (${resolvedProfile.origin}): ")
                ?: throw AuthException(
                    "No interactive TTY available to read API token securely. " +
                        "For headless setup, write '$credentialsPath' (mode 0600) directly.",
                )
        val token = rawToken.trim()
        if (token.isEmpty()) {
            throw AuthException("API token cannot be empty")
        }
        return token
    }

    private fun verifyCredentials(
        ctx: CliContext,
        resolvedProfile: ResolvedProfileConfig,
        token: String,
    ): io.jkscli.core.model.WhoAmI {
        val connectionConfig =
            JenkinsConnectionConfig(
                baseUrl = resolvedProfile.url,
                user = resolvedProfile.user,
                token = token,
                tlsTrustPemPath = resolvedProfile.tlsTrust?.let { Path.of(it) },
                allowInsecureLocalhost = resolvedProfile.allowInsecureLocalhost,
            )
        val whoAmI =
            ctx.deps.clientFactory(connectionConfig).use { client ->
                runBlocking { client.whoAmI() }
            }
        if (!whoAmI.authenticated) {
            throw AuthException("Jenkins rejected credentials for '${resolvedProfile.user}' at '${resolvedProfile.url}'")
        }
        return whoAmI
    }

    private fun renderLoginSuccess(
        ctx: CliContext,
        profileName: String,
        resolvedProfile: ResolvedProfileConfig,
        resolvedUser: String,
        credentialsPath: Path,
    ) {
        when {
            ctx.global.json -> {
                val payload =
                    AuthStatusJson(
                        profile = profileName,
                        url = resolvedProfile.url,
                        user = resolvedProfile.user,
                        resolvedUser = resolvedUser,
                        authenticated = true,
                    )
                echoMachine(JsonCodec.encode(AuthStatusJson.serializer(), payload))
            }

            ctx.global.quiet -> echoMachine(profileName)

            else -> {
                echo("Logged in as '$resolvedUser' on profile '$profileName' (${resolvedProfile.url}).")
                echo("Saved origin-bound token (0600) to $credentialsPath.")
            }
        }
    }

    private fun resolveLoginProfileName(
        ctx: CliContext,
        existingProfiles: List<String>,
    ): String {
        ctx.global.profile?.let { return it }
        ctx.env()["JKS_PROFILE"]?.takeIf { it.isNotBlank() }?.let { return it }

        val defaultSuggestion = existingProfiles.firstOrNull() ?: "work"
        val entered =
            ctx.deps.lineReader("Profile name [$defaultSuggestion]: ")?.trim()
                ?: throw UsageException("No profile specified and no interactive input available. Pass -P <name>.")
        return entered.ifEmpty { defaultSuggestion }
    }

    private fun promptNewProfile(
        ctx: CliContext,
        profileName: String,
    ): Pair<ProfileConfigYaml, ResolvedProfileConfig> {
        val rawUrl =
            ctx.deps.lineReader("Jenkins URL (e.g. https://jenkins.example.com): ")?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: throw UsageException("Jenkins URL is required to create profile '$profileName'")
        val normalizedUrl = Origin.normalizeBaseUrl(rawUrl)
        val origin = Origin.parse(normalizedUrl)

        val defaultUser = ctx.env()["USER"]?.takeIf { it.isNotBlank() }
        val userPrompt = if (defaultUser != null) "Jenkins username [$defaultUser]: " else "Jenkins username: "
        val enteredUser = ctx.deps.lineReader(userPrompt)?.trim()
        val user =
            enteredUser?.ifEmpty { defaultUser }
                ?: defaultUser
                ?: throw UsageException("Jenkins username is required to create profile '$profileName'")

        val profileYaml = ProfileConfigYaml(url = normalizedUrl, user = user)
        val resolved =
            ResolvedProfileConfig(
                name = profileName,
                url = normalizedUrl,
                origin = origin,
                user = user,
                tlsTrust = null,
                allowUnlistedJobs = false,
                allowUnrestrictedApi = false,
                allowInsecureLocalhost = false,
                requireTtyForProtected = true,
                protectedBranches = emptySet(),
                protectedParams = emptyMap(),
                aliases = emptyMap(),
                jobs = emptyMap(),
            )
        return profileYaml to resolved
    }
}

@Spec("AUTH-06")
class AuthStatusCommand : JksSubcommand(name = "status") {
    override fun run() {
        val ctx = effectiveContext()
        val profile = ctx.resolveProfile()

        val whoAmI =
            ctx.openClient(profile).use { client ->
                runBlocking { client.whoAmI() }
            }

        if (!whoAmI.authenticated) {
            throw AuthException("Jenkins returned unauthenticated status for profile '${profile.name}'")
        }

        when {
            ctx.global.json -> {
                val payload =
                    AuthStatusJson(
                        profile = profile.name,
                        url = profile.url,
                        user = profile.user,
                        resolvedUser = whoAmI.name,
                        authenticated = whoAmI.authenticated,
                    )
                echoMachine(JsonCodec.encode(AuthStatusJson.serializer(), payload))
            }

            ctx.global.quiet -> echoMachine("${profile.name} ${whoAmI.name}")

            else -> {
                echo("Profile:       ${profile.name}")
                echo("URL:           ${profile.url}")
                echo("User:          ${whoAmI.name} (configured: ${profile.user})")
                echo("Authenticated: ${whoAmI.authenticated}")
            }
        }
    }
}

@Spec("AUTH-06")
class AuthLogoutCommand : JksSubcommand(name = "logout") {
    override fun run() {
        val ctx = effectiveContext()
        // Allow explicit `-P <name>` to remove an orphaned token even if `profiles/<name>.yaml` was already deleted.
        val profileName =
            ctx.global.profile?.let { IdentifierRules.validateProfileName(it) }
                ?: ctx.resolveProfile().name
        val removed = ctx.credentialStore().delete(profileName)

        when {
            ctx.global.json ->
                echoMachine(JsonCodec.encode(AuthLogoutJson.serializer(), AuthLogoutJson(profile = profileName, removed = removed)))

            ctx.global.quiet -> echoMachine(profileName)

            removed -> echo("Removed stored token for profile '$profileName'.")

            else -> echo("No stored token found for profile '$profileName'.")
        }
    }
}

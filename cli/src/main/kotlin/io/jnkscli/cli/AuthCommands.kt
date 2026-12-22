package io.jnkscli.cli

import com.github.ajalt.clikt.core.NoOpCliktCommand
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.enum
import io.jnkscli.core.config.ConfigLoader
import io.jnkscli.core.config.ContextResolver
import io.jnkscli.core.config.ProfileConfigYaml
import io.jnkscli.core.config.ResolvedProfileConfig
import io.jnkscli.core.io.JsonCodec
import io.jnkscli.core.io.SafePathResolver
import io.jnkscli.core.model.AuthException
import io.jnkscli.jenkins.LoopbackGuard
import io.jnkscli.core.model.Credential
import io.jnkscli.core.model.CredentialBackend
import io.jnkscli.core.model.IdentifierRules
import io.jnkscli.core.model.Origin
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.UsageException
import io.jnkscli.core.model.WhoAmI
import io.jnkscli.core.text.nullIfBlank
import io.jnkscli.core.text.trimmedOrNull
import io.jnkscli.jenkins.JenkinsConnectionConfig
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

internal enum class CredentialStoreOption(
    val cliName: String,
    val backend: CredentialBackend.Storable,
) {
    FILE(CredentialBackend.File.wireName, CredentialBackend.File),
    KEYCHAIN(CredentialBackend.Keychain.wireName, CredentialBackend.Keychain),
}

@Spec("AUTH-05", "AUTH-01", "AUTH-08")
internal data class LoginOutcome(
    val profileName: String,
    val profile: ResolvedProfileConfig,
    val resolvedUser: String,
    val targetDescription: String,
    val defaultProfileChanged: Boolean,
)

@Spec("AUTH-05", "AUTH-01", "AUTH-08")
internal fun executeInteractiveLogin(
    ctx: CliContext,
    profileName: String,
    storeOption: CredentialStoreOption?,
    echoErr: (String) -> Unit,
): LoginOutcome {
    val configDir = ctx.configDir()
    val existingProfileNames = ConfigLoader.listProfileNames(configDir)
    IdentifierRules.validateProfileName(profileName)

    val (pendingProfileYaml, resolvedProfile) = loadOrPromptProfileForLogin(ctx, configDir, profileName, existingProfileNames)
    // AUTH-02: reject disallowed plain HTTP transport BEFORE prompting for any API token.
    LoopbackGuard.requireAllowedTransport(resolvedProfile.origin, resolvedProfile.allowInsecureLocalhost)
    val effectiveBackend = resolveLoginBackendForLogin(profileName, resolvedProfile.credentialBackend, storeOption)
    val targetDescription = prepareBackendForLogin(ctx, effectiveBackend)

    val token = promptApiTokenForLogin(ctx, resolvedProfile, targetDescription, echoErr)
    val whoAmI = verifyCredentialsForLogin(ctx, resolvedProfile, token)

    // AUTH-05 / AUTH-08: persist the credential first so a failed keychain/file write never leaves an orphaned profile.
    ctx.writableCredentialStoreFor(effectiveBackend).save(
        profileName,
        Credential(origin = resolvedProfile.origin, token = token),
    )
    val defaultChanged =
        persistProfileAfterLogin(
            configDir = configDir,
            profileName = profileName,
            pendingProfileYaml = pendingProfileYaml,
            previousBackend = resolvedProfile.credentialBackend,
            effectiveBackend = effectiveBackend,
            storeOption = storeOption,
        )
    if (pendingProfileYaml == null && resolvedProfile.credentialBackend is CredentialBackend.Storable && resolvedProfile.credentialBackend != effectiveBackend) {
        val oldStore = resolvedProfile.credentialBackend.wireName
        echoErr(
            "Note: switched credential store from '$oldStore' to '${effectiveBackend.wireName}'. " +
                "Remove any old token with: jnks auth logout -P $profileName --store $oldStore",
        )
    }
    return LoginOutcome(
        profileName = profileName,
        profile = ConfigLoader.loadProfile(configDir, profileName),
        resolvedUser = whoAmI.name,
        targetDescription = targetDescription,
        defaultProfileChanged = defaultChanged,
    )
}

private fun persistProfileAfterLogin(
    configDir: Path,
    profileName: String,
    pendingProfileYaml: ProfileConfigYaml?,
    previousBackend: CredentialBackend,
    effectiveBackend: CredentialBackend.Storable,
    storeOption: CredentialStoreOption?,
): Boolean {
    if (pendingProfileYaml != null) {
        val withStore =
            if (effectiveBackend == CredentialBackend.Keychain) {
                pendingProfileYaml.copy(credentialStore = effectiveBackend.wireName)
            } else {
                pendingProfileYaml
            }
        ConfigLoader.saveProfile(configDir, profileName, withStore)
    } else if (storeOption != null && previousBackend != effectiveBackend) {
        ConfigLoader.updateProfileCredentialStore(configDir, profileName, effectiveBackend)
    }
    if (ConfigLoader.readDefaultProfile(configDir) == null) {
        ConfigLoader.setDefaultProfile(configDir, profileName)
        return true
    }
    return false
}

private fun resolveLoginBackendForLogin(
    profileName: String,
    profileBackend: CredentialBackend,
    storeOption: CredentialStoreOption?,
): CredentialBackend.Storable {
    storeOption?.backend?.let { return it }
    return when (profileBackend) {
        is CredentialBackend.Storable -> profileBackend
        is CredentialBackend.TokenCommand ->
            throw UsageException(
                "Profile '$profileName' uses 'token_cmd'; tokens are supplied dynamically and cannot be saved with 'jnks auth login'. " +
                    "Run 'jnks auth status -P $profileName' to verify, or pass --store file|keychain to switch backends.",
            )
    }
}

private fun prepareBackendForLogin(
    ctx: CliContext,
    backend: CredentialBackend.Storable,
): String =
    when (backend) {
        CredentialBackend.File -> {
            val fileStore = ctx.credentialStore()
            // AUTH-01: guard credentials location BEFORE prompting for any secret.
            fileStore.verifySafeForLogin(ctx.deps.processRunner)
            val modeLabel = if (SafePathResolver.isWindowsHost()) "owner-only ACL" else "0600"
            "${fileStore.credentialsPath} ($modeLabel)"
        }

        CredentialBackend.Keychain -> CredentialBackend.Keychain.displayName
    }

private fun loadOrPromptProfileForLogin(
    ctx: CliContext,
    configDir: Path,
    profileName: String,
    existingProfileNames: List<String>,
): Pair<ProfileConfigYaml?, ResolvedProfileConfig> =
    if (profileName !in existingProfileNames) {
        promptNewProfileForLogin(ctx, profileName)
    } else {
        null to ConfigLoader.loadProfile(configDir, profileName)
    }

private fun promptApiTokenForLogin(
    ctx: CliContext,
    resolvedProfile: ResolvedProfileConfig,
    targetDescription: String,
    echoErr: (String) -> Unit,
): String {
    // Phase 0 #2: verified on Jenkins 2.580.3 LTS (`/me/configure` returns 404).
    echoErr("Create or copy an API token at: ${resolvedProfile.url}/me/security/")

    // Phase 0 Gate 1 finding #2: read hidden token via JDK System.console().readPassword().
    val rawToken =
        ctx.deps.passwordReader("API token for '${resolvedProfile.user}' (${resolvedProfile.origin}): ")
            ?: throw AuthException(
                "No interactive TTY available to read API token securely. " +
                    "For headless setup, configure 'token_cmd' or write $targetDescription directly.",
            )
    return rawToken.trimmedOrNull() ?: throw AuthException("API token cannot be blank")
}

private fun verifyCredentialsForLogin(
    ctx: CliContext,
    resolvedProfile: ResolvedProfileConfig,
    token: String,
): WhoAmI {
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

private fun promptNewProfileForLogin(
    ctx: CliContext,
    profileName: String,
): Pair<ProfileConfigYaml, ResolvedProfileConfig> {
    val rawUrl =
        ctx.deps.lineReader("Jenkins URL (e.g. https://jenkins.example.com): ").trimmedOrNull()
            ?: throw UsageException("Jenkins URL is required to create profile '$profileName'")
    val normalizedUrl = Origin.normalizeBaseUrl(rawUrl)
    val origin = Origin.parse(normalizedUrl)

    val defaultUser = ctx.env()["USER"].nullIfBlank() ?: ctx.env()["USERNAME"].nullIfBlank()
    val userPrompt = if (defaultUser != null) "Jenkins username [$defaultUser]: " else "Jenkins username: "
    val rawUser =
        ctx.deps.lineReader(userPrompt)
            ?: throw UsageException("Jenkins username is required to create profile '$profileName'")
    val user =
        rawUser.trimmedOrNull()
            ?: defaultUser
            ?: throw UsageException("Jenkins username is required to create profile '$profileName'")

    val profileYaml = ProfileConfigYaml(url = normalizedUrl, user = user)
    val resolved =
        ResolvedProfileConfig(
            name = profileName,
            url = normalizedUrl,
            origin = origin,
            user = user,
        )
    return profileYaml to resolved
}

@Spec("AUTH-05", "AUTH-01", "AUTH-08")
class AuthLoginCommand : JnksSubcommand(name = "login") {
    private val storeOption by option("--store", help = "Credential storage backend (file or keychain)")
        .enum<CredentialStoreOption>(key = CredentialStoreOption::cliName)

    override fun run() {
        val ctx = effectiveContext()
        val existingProfileNames = ConfigLoader.listProfileNames(ctx.configDir())
        val profileName = resolveLoginProfileName(ctx, existingProfileNames)
        val outcome = executeInteractiveLogin(ctx, profileName, storeOption) { msg -> echo(msg, err = true) }
        renderLoginSuccess(ctx, outcome.profileName, outcome.profile, outcome.resolvedUser, outcome.targetDescription)
    }

    private fun renderLoginSuccess(
        ctx: CliContext,
        profileName: String,
        resolvedProfile: ResolvedProfileConfig,
        resolvedUser: String,
        targetDescription: String,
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
                val safeUser = TerminalSanitizer.sanitizeCell(resolvedUser)
                echo("Logged in as '$safeUser' on profile '$profileName' (${resolvedProfile.url}).")
                echo("Saved origin-bound token to $targetDescription.")
            }
        }
    }

    private fun resolveLoginProfileName(
        ctx: CliContext,
        existingProfiles: List<String>,
    ): String {
        ctx.global.profile?.let { return it }
        ctx.env()[ContextResolver.PROFILE_ENV].nullIfBlank()?.let { return it }

        val defaultSuggestion = existingProfiles.firstOrNull() ?: "work"
        val entered =
            ctx.deps.lineReader("Profile name [$defaultSuggestion]: ")?.trim()
                ?: throw UsageException("No profile specified and no interactive input available. Pass -P <name>.")
        return entered.ifEmpty { defaultSuggestion }
    }
}

@Spec("AUTH-06")
class AuthStatusCommand : JnksSubcommand(name = "status") {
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
                val safeUser = TerminalSanitizer.sanitizeCell(whoAmI.name)
                echo("Profile:       ${profile.name}")
                echo("URL:           ${profile.url}")
                echo("User:          $safeUser (configured: ${profile.user})")
                echo("Authenticated: ${whoAmI.authenticated}")
            }
        }
    }
}

@Spec("AUTH-06", "AUTH-08")
class AuthLogoutCommand : JnksSubcommand(name = "logout") {
    private val storeOption by option("--store", help = "Credential storage backend (file or keychain)")
        .enum<CredentialStoreOption>(key = CredentialStoreOption::cliName)

    override fun run() {
        val ctx = effectiveContext()
        // Allow explicit `-P <name>` to remove an orphaned token even if `profiles/<name>.yaml` was already deleted.
        val (profileName, backend) = resolveLogoutTarget(ctx)
        val removed = ctx.writableCredentialStoreFor(backend).delete(profileName)

        when {
            ctx.global.json ->
                echoMachine(JsonCodec.encode(AuthLogoutJson.serializer(), AuthLogoutJson(profile = profileName, removed = removed)))

            ctx.global.quiet -> echoMachine(profileName)

            removed -> echo("Removed stored token for profile '$profileName'.")

            else -> echo("No stored token found for profile '$profileName'.")
        }
    }

    private fun resolveLogoutTarget(ctx: CliContext): Pair<String, CredentialBackend.Storable> {
        val explicitName =
            (ctx.global.profile ?: ctx.env()[ContextResolver.PROFILE_ENV].nullIfBlank())
                ?.let(IdentifierRules::validateProfileName)
        if (explicitName != null) {
            val configDir = ctx.configDir()
            val profileBackend =
                if (ConfigLoader.hasProfileFile(configDir, explicitName)) {
                    ConfigLoader.loadProfile(configDir, explicitName).credentialBackend
                } else {
                    null
                }
            return explicitName to requireLogoutBackend(explicitName, profileBackend)
        }
        val profile = ctx.resolveProfile()
        return profile.name to requireLogoutBackend(profile.name, profile.credentialBackend)
    }

    private fun requireLogoutBackend(
        profileName: String,
        profileBackend: CredentialBackend?,
    ): CredentialBackend.Storable {
        storeOption?.backend?.let { return it }
        return when (profileBackend) {
            null -> CredentialBackend.File
            is CredentialBackend.Storable -> profileBackend
            is CredentialBackend.TokenCommand ->
                throw UsageException(
                    "Profile '$profileName' uses 'token_cmd'; revoke its token in '${profileBackend.command.first()}' instead.",
                )
        }
    }
}

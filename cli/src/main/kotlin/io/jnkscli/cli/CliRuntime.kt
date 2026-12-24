package io.jnkscli.cli

import com.github.ajalt.clikt.core.CliktCommand
import io.jnkscli.core.config.ConfigLoader
import io.jnkscli.core.config.ContextResolver
import io.jnkscli.core.config.ResolvedConfig
import io.jnkscli.core.config.ResolvedJobConfig
import io.jnkscli.core.config.ResolvedProfileConfig
import io.jnkscli.core.model.AuthException
import io.jnkscli.core.model.CredentialBackend
import io.jnkscli.core.model.CredentialProvider
import io.jnkscli.core.model.CredentialStore
import io.jnkscli.core.model.DesktopNotifier
import io.jnkscli.core.model.GitContext
import io.jnkscli.core.model.JenkinsLink
import io.jnkscli.core.model.JobReference
import io.jnkscli.core.model.ProcessRunner
import io.jnkscli.core.model.RunId
import io.jnkscli.core.model.Target
import io.jnkscli.core.model.requireUsage
import io.jnkscli.core.text.nullIfBlank
import io.jnkscli.jenkins.JenkinsClient
import io.jnkscli.jenkins.JenkinsConnectionConfig
import io.jnkscli.os.FileCredentialStore
import io.jnkscli.os.GitContextResolver
import io.jnkscli.os.JvmProcessRunner
import io.jnkscli.os.OsKeychainCredentialStore
import io.jnkscli.os.PlatformDesktopNotifier
import io.jnkscli.os.TokenCommandCredentialStore
import kotlinx.coroutines.delay
import java.io.OutputStream
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds

data class GlobalOptions(
    val profile: String? = null,
    val json: Boolean = false,
    val quiet: Boolean = false,
    val noColor: Boolean = false,
)

/**
 * Injectable runtime dependencies for the CLI (enables 100% deterministic offline tests).
 */
class CliDependencies(
    val configDirProvider: () -> Path = { ConfigLoader.defaultConfigDir() },
    val envProvider: () -> Map<String, String> = { System.getenv() },
    val workingDirProvider: () -> Path = { Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize() },
    val processRunner: ProcessRunner = JvmProcessRunner(),
    val credentialStoreFactory: (Path) -> FileCredentialStore = { configDir ->
        FileCredentialStore(FileCredentialStore.defaultPath(configDir, envProvider()))
    },
    val keychainStoreFactory: (Path, ProcessRunner) -> CredentialStore = { configDir, runner ->
        OsKeychainCredentialStore(configDir, runner)
    },
    val clientFactory: (JenkinsConnectionConfig) -> JenkinsClient = { cfg -> JenkinsClient(cfg) },
    /**
     * Phase 0 Gate 1 finding #2: Mordant's `prompt(hideInput = true)` echoed secrets in a real PTY
     * under GraalVM native-image. Always use JDK `System.console().readPassword()` for token prompts.
     */
    val passwordReader: (String) -> String? = { prompt ->
        System.console()?.readPassword("%s", prompt)?.concatToString()
    },
    val lineReader: (String) -> String? = { prompt ->
        val console = System.console()
        if (console != null) {
            console.readLine("%s", prompt)
        } else {
            print(prompt)
            readlnOrNull()
        }
    },
    val sleepMillis: suspend (Long) -> Unit = { ms -> delay(ms.milliseconds) },
    val nowMillis: () -> Long = { System.currentTimeMillis() },
    val minPollIntervalMillis: Long = 5_000L,
    val rawOut: OutputStream = System.out,
    val isStdoutTty: () -> Boolean = ::detectStdoutTty,
    val isStdinTty: () -> Boolean = { System.console() != null },
    val terminalWidth: () -> Int? = { null },
    val desktopNotifierFactory: () -> DesktopNotifier = { PlatformDesktopNotifier.forHost(processRunner, env = envProvider()) },
    val notificationAttemptTimeoutMillis: Long = DesktopNotifier.DEFAULT_TIMEOUT_MILLIS,
    val notificationDrainTimeoutMillis: Long = WatchNotificationDispatcher.DEFAULT_DRAIN_TIMEOUT_MILLIS,
)

private val cachedStdoutTty: Boolean by lazy {
    if (System.console() != null) return@lazy true
    val osName = System.getProperty("os.name").orEmpty().lowercase()
    if ("win" in osName) return@lazy false
    // CLI-06: when stdin is redirected (e.g. `jnks run log foo#1 < /dev/null`), System.console() is null
    // even though stdout is still an interactive terminal; probe FD 1 directly via POSIX `test -t 1`.
    runCatching {
        val proc =
            ProcessBuilder("/bin/sh", "-c", "test -t 1")
                .redirectOutput(ProcessBuilder.Redirect.INHERIT)
                .start()
        proc.waitFor(500L, TimeUnit.MILLISECONDS) && proc.exitValue() == 0
    }.getOrDefault(false)
}

internal fun detectStdoutTty(): Boolean = cachedStdoutTty

data class ResolvedRunInput(
    val profile: ResolvedProfileConfig,
    val runId: RunId,
    val jenkinsJobPath: String,
    val jobDisplayName: String,
    val configuredJob: ResolvedJobConfig?,
)

/** The profile a command works with and the job it was asked for, if any. */
internal data class JobSelection(
    val profile: ResolvedProfileConfig,
    val target: Target?,
    val fromLink: Boolean = false,
)

class CliContext(
    val deps: CliDependencies,
    val global: GlobalOptions,
    private val warningSink: (String) -> Unit = { System.err.println(it) },
    private val detectedTerminalWidth: Int? = null,
) {
    private var cachedGitContext: GitContext? = null
    private var gitContextLoaded: Boolean = false
    private var upstreamWarningPrinted: Boolean = false

    fun configDir(): Path = deps.configDirProvider()

    fun env(): Map<String, String> = deps.envProvider()

    fun credentialStore(): FileCredentialStore = deps.credentialStoreFactory(configDir())

    // AUTH-08: select the profile's configured credential provider (read-only or storable).
    fun credentialProviderFor(backend: CredentialBackend): CredentialProvider =
        when (backend) {
            is CredentialBackend.Storable -> writableCredentialStoreFor(backend)
            is CredentialBackend.TokenCommand -> TokenCommandCredentialStore(backend, deps.processRunner)
        }

    // AUTH-08: select a writable credential store for `jnks auth login` / `logout`.
    fun writableCredentialStoreFor(backend: CredentialBackend.Storable): CredentialStore =
        when (backend) {
            CredentialBackend.File -> credentialStore()
            CredentialBackend.Keychain -> deps.keychainStoreFactory(configDir(), deps.processRunner)
        }

    fun gitContext(): GitContext? {
        if (!gitContextLoaded) {
            gitContextLoaded = true
            cachedGitContext = GitContextResolver(deps.processRunner).resolve(deps.workingDirProvider())
        }
        return cachedGitContext
    }

    fun emitUpstreamWarningIfNeeded(command: CliktCommand) {
        if (upstreamWarningPrinted) return
        val warning = gitContext()?.upstreamMismatchWarning ?: return
        upstreamWarningPrinted = true
        command.echo(warning, err = true)
    }

    fun warn(message: String) {
        warningSink(message)
    }

    internal fun useColor(): Boolean = deps.isStdoutTty() && !global.noColor

    internal fun tableFormatter(): AlignedTableFormatter =
        AlignedTableFormatter(
            color = useColor(),
            maxWidth = if (deps.isStdoutTty()) resolveEffectiveTerminalWidth() else null,
        )

    private fun resolveEffectiveTerminalWidth(): Int =
        deps.terminalWidth()?.takeIf { it > 0 }
            ?: env()["COLUMNS"]?.trim()?.toIntOrNull()?.takeIf { it > 0 }
            ?: detectedTerminalWidth?.takeIf { it > 0 }
            ?: DEFAULT_TERMINAL_WIDTH

    private companion object {
        const val DEFAULT_TERMINAL_WIDTH = 120
    }

    fun loadAllConfigWithWarnings(): ResolvedConfig {
        val loaded = ConfigLoader.loadWithWarnings(configDir())
        loaded.warnings.forEach(warningSink)
        return loaded.config
    }

    fun resolveProfile(explicitOverride: String? = null): ResolvedProfileConfig {
        val flagProfile = explicitOverride ?: global.profile
        val envProfile = env()[ContextResolver.PROFILE_ENV].nullIfBlank()

        // CONFIG-02: when profile is explicitly named via flag, `<profile>@`, or env var,
        // load ONLY that profile so an unrelated malformed profile file never blocks this call.
        val directName = flagProfile ?: envProfile
        if (directName != null) {
            return ConfigLoader.loadProfile(configDir(), directName)
        }

        val allConfig = loadAllConfigWithWarnings()
        return ContextResolver.resolveProfile(
            config = allConfig,
            explicitProfile = null,
            envProfile = null,
            gitContext = gitContext(),
        )
    }

    fun openClient(profile: ResolvedProfileConfig): JenkinsClient {
        val provider = credentialProviderFor(profile.credentialBackend)
        val credential =
            provider.load(profile.name, profile.origin)
                ?: throw AuthException(
                    "Not authenticated for profile '${profile.name}'. Run: jnks auth login -P ${profile.name}",
                )

        val connectionConfig =
            JenkinsConnectionConfig(
                baseUrl = profile.url,
                user = profile.user,
                token = credential.token,
                tlsTrustPemPath = profile.tlsTrust?.let { Path.of(it) },
                allowInsecureLocalhost = profile.allowInsecureLocalhost,
                requestTimeoutMillis =
                    profile.requestTimeoutSeconds?.times(1_000L)
                        ?: JenkinsConnectionConfig.DEFAULT_REQUEST_TIMEOUT_MILLIS,
                idleTimeoutMillis =
                    profile.idleTimeoutSeconds?.times(1_000L)
                        ?: JenkinsConnectionConfig.DEFAULT_IDLE_TIMEOUT_MILLIS,
            )
        return deps.clientFactory(connectionConfig)
    }

    /** Reads a run named on the command line, as a run ID (`NAMING-01`) or a build link (`NAMING-04`). */
    fun resolveRunInput(raw: String): ResolvedRunInput {
        if (JenkinsLink.isLink(raw)) {
            val profile = resolveProfile()
            return runInput(profile, linkResolver(profile).run(raw))
        }
        val parsed = RunId.parse(raw)
        val profile = profileFor(parsed, kind = "run ID")
        return runInput(profile, parsed)
    }

    /**
     * Reads the profile, job and branch named on the command line, as a target, `-j`/`-b` or a job link
     * (`CONFIG-04`, `NAMING-04`). The target is null when nothing was named.
     */
    internal fun selectJob(
        positionalTarget: String? = null,
        job: String? = null,
        branch: String? = null,
    ): JobSelection {
        ContextResolver.rejectConflictingTargetAndFlags(positionalTarget, job, branch)
        val link = (positionalTarget ?: job)?.takeIf(JenkinsLink::isLink)
        if (link != null) {
            val profile = resolveProfile()
            return JobSelection(profile, linkResolver(profile).job(link, branch), fromLink = true)
        }
        val target = ContextResolver.parseTargetOrFlags(positionalTarget, job, branch)
        return JobSelection(profileFor(target, kind = "target"), target)
    }

    private fun linkResolver(profile: ResolvedProfileConfig) =
        LinkResolver(profile) { loadAllConfigWithWarnings().profiles.values }

    private fun profileFor(
        reference: JobReference?,
        kind: String,
    ): ResolvedProfileConfig {
        val named = reference?.profile
        requireUsage(named == null || global.profile == null || named == global.profile) {
            "Conflicting profiles: $kind specifies '$named@' but -P/--profile specifies '${global.profile}'"
        }
        return resolveProfile(explicitOverride = named)
    }

    private fun runInput(
        profile: ResolvedProfileConfig,
        parsed: RunId,
    ): ResolvedRunInput {
        val configuredJob = profile.findJobByAliasOrPath(parsed.job)
        val jenkinsJobPath = configuredJob?.path ?: parsed.job.trim('/')
        val jobDisplayName = configuredJob?.alias ?: jenkinsJobPath
        return ResolvedRunInput(
            profile = profile,
            runId = parsed,
            jenkinsJobPath = jenkinsJobPath,
            jobDisplayName = jobDisplayName,
            configuredJob = configuredJob,
        )
    }
}

internal fun CliktCommand.requireCliContext(): CliContext =
    currentContext.findObject<CliContext>()
        ?: error("CliContext not initialized on root command")

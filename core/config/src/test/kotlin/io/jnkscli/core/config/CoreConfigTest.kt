package io.jnkscli.core.config

import io.jnkscli.core.model.CredentialBackend
import io.jnkscli.core.model.GitContext
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.JenkinsJobPath
import io.jnkscli.core.model.RunId
import io.jnkscli.core.model.Target
import io.jnkscli.core.model.UsageException
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CoreConfigTest {
    @Test
    fun `loads config profile and companion aliases with S2 union-intersection merge`(
        @TempDir configDir: Path,
    ) {
        Files.createDirectories(configDir.resolve("profiles"))

        Files.writeString(
            configDir.resolve("config.yaml"),
            """
            default_profile: work
            protected_branches:
              - main
              - develop
              - "release/*"
            protected_params:
              TARGET_ENV:
                safe_values: ["NONE", "", "DEV"]
            aliases:
              clean-build:
                CLEAN_WORKSPACE: "true"
            """.trimIndent(),
        )

        val absoluteCaPath =
            configDir.toAbsolutePath().root
                .resolve("etc")
                .resolve("ssl")
                .resolve("corp-ca.pem")
                .normalize()
        val yamlCaPath = absoluteCaPath.toString().replace('\\', '/')

        Files.writeString(
            configDir.resolve("profiles/work.yaml"),
            """
            url: https://jenkins.example.com/jenkins/
            user: jdoe
            tls_trust: $yamlCaPath
            allow_unlisted_jobs: false
            allow_unrestricted_api: false
            allow_insecure_localhost: false
            require_tty_for_protected: true
            protected_branches:
              - "hotfix/*"
            aliases:
              no-e2e:
                RUN_E2E: "inline-value"
            jobs:
              service-a:
                path: Platform/CI-Service-A
                repo_match: "*/service-a"
                protected_params:
                  RELEASE_ARTIFACT:
                    safe_values: ["false"]
                  TARGET_ENV:
                    # Attempting to widen with "STAGING" must be intersected with config.yaml's ["NONE", "", "DEV"]
                    safe_values: ["NONE", "STAGING"]
                aliases:
                  smoke:
                    TEST_FILTER: "INLINE_SMOKE"
              service-a-e2e:
                path: Platform/Test/Service-A-E2E
                triggerable: false
            """.trimIndent(),
        )

        Files.writeString(
            configDir.resolve("profiles/work.aliases.yaml"),
            """
            aliases:
              no-e2e:
                RUN_E2E: "false"
            jobs:
              service-a:
                param_aliases:
                  filter: TEST_FILTER
                  e2e: RUN_E2E
                aliases:
                  smoke:
                    TEST_FILTER: "SMOKE"
                    RUN_E2E: "true"
            """.trimIndent(),
        )

        val resolved = ConfigLoader.load(configDir)
        assertEquals("work", resolved.defaultProfile)

        val work = assertNotNull(resolved.profiles["work"])
        assertEquals("https://jenkins.example.com/jenkins", work.url)
        assertEquals("https://jenkins.example.com", work.origin.canonical())
        assertEquals("jdoe", work.user)
        assertEquals(absoluteCaPath.toString(), work.tlsTrust)
        assertTrue(work.requireTtyForProtected)
        assertFalse(work.allowUnrestrictedApi)

        // S2 union-additive protected_branches
        assertEquals(setOf("main", "develop", "release/*", "hotfix/*"), work.protectedBranches)

        // Aliases overlay precedence: config.yaml < inline profile < *.aliases.yaml
        assertEquals(mapOf("CLEAN_WORKSPACE" to "true"), work.aliases["clean-build"])
        assertEquals(mapOf("RUN_E2E" to "false"), work.aliases["no-e2e"])

        val serviceA = assertNotNull(work.jobs["service-a"])
        assertEquals("Platform/CI-Service-A", serviceA.path)
        assertEquals("*/service-a", serviceA.repoMatch)
        assertTrue(serviceA.triggerable)
        // S2 intersection: ["NONE", "", "DEV"] intersect ["NONE", "STAGING"] == ["NONE"]
        assertEquals(setOf("NONE"), serviceA.protectedParams["TARGET_ENV"])
        assertEquals(setOf("false"), serviceA.protectedParams["RELEASE_ARTIFACT"])
        // Job aliases overlay wins over inline job alias
        assertEquals(mapOf("TEST_FILTER" to "SMOKE", "RUN_E2E" to "true"), serviceA.aliases["smoke"])
        assertEquals(mapOf("filter" to "TEST_FILTER", "e2e" to "RUN_E2E"), serviceA.paramAliases)

        val e2e = assertNotNull(work.jobs["service-a-e2e"])
        assertFalse(e2e.triggerable)
    }

    @Test
    fun `aliases overlay enforces strict closed schema and rejects unknown keys or unknown jobs`(
        @TempDir configDir: Path,
    ) {
        Files.createDirectories(configDir.resolve("profiles"))
        Files.writeString(
            configDir.resolve("profiles/work.yaml"),
            """
            url: https://jenkins.example.com
            user: jdoe
            jobs:
              service-a:
                path: Platform/CI-Service-A
            """.trimIndent(),
        )

        // 1. Disallowed top-level key (`url`)
        Files.writeString(
            configDir.resolve("profiles/work.aliases.yaml"),
            """
            url: https://evil.example.com
            aliases: {}
            """.trimIndent(),
        )
        assertFailsWith<UsageException> { ConfigLoader.load(configDir) }

        // 2. Disallowed job-level key (`protected_params`)
        Files.writeString(
            configDir.resolve("profiles/work.aliases.yaml"),
            """
            jobs:
              service-a:
                protected_params:
                  TARGET_ENV:
                    safe_values: ["PROD"]
            """.trimIndent(),
        )
        assertFailsWith<UsageException> { ConfigLoader.load(configDir) }

        // 3. Unknown job alias not defined in profiles/work.yaml
        Files.writeString(
            configDir.resolve("profiles/work.aliases.yaml"),
            """
            jobs:
              nonexistent-job:
                aliases:
                  fast:
                    FAST: "true"
            """.trimIndent(),
        )
        assertFailsWith<UsageException> { ConfigLoader.load(configDir) }

        // 4. Orphan aliases file with no matching profile
        Files.delete(configDir.resolve("profiles/work.aliases.yaml"))
        Files.writeString(configDir.resolve("profiles/orphan.aliases.yaml"), "aliases: {}\n")
        assertFailsWith<UsageException> { ConfigLoader.load(configDir) }
    }

    @Test
    fun `context resolver handles precedence, repo_match globs, ambiguity, and branch inference`(
        @TempDir configDir: Path,
    ) {
        Files.createDirectories(configDir.resolve("profiles"))
        Files.writeString(configDir.resolve("config.yaml"), "default_profile: personal\n")
        Files.writeString(
            configDir.resolve("profiles/work.yaml"),
            """
            url: https://jenkins.work.example.com
            user: jdoe
            jobs:
              service-a:
                path: Platform/CI-Service-A
                repo_match: "*/service-a"
            """.trimIndent(),
        )
        Files.writeString(
            configDir.resolve("profiles/personal.yaml"),
            """
            url: https://ci.personal.example.com
            user: jane
            jobs:
              homelab:
                path: Home/Lab
                repo_match: "*/homelab"
            """.trimIndent(),
        )

        val config = ConfigLoader.load(configDir)

        // Explicit flag wins over env and git
        val gitServiceA = GitContext(normalizedRemoteUrl = "gitlab.example.com/platform/service-a", localBranch = "feature/x", upstreamBranch = "develop")
        assertEquals("personal", ContextResolver.resolveProfile(config, explicitProfile = "personal", envProfile = "work", gitContext = gitServiceA).name)

        // Env wins over git
        assertEquals("personal", ContextResolver.resolveProfile(config, explicitProfile = null, envProfile = "personal", gitContext = gitServiceA).name)

        // Git repo_match wins over default_profile
        val inferredWork = ContextResolver.resolveProfile(config, explicitProfile = null, envProfile = null, gitContext = gitServiceA)
        assertEquals("work", inferredWork.name)
        assertEquals("Platform/CI-Service-A", ContextResolver.resolveJob(inferredWork, gitContext = gitServiceA)?.jenkinsPath)

        // Glob must NOT match sibling suffix or prefix
        val unrelatedGit = GitContext(normalizedRemoteUrl = "gitlab.example.com/platform/my-service-a")
        assertEquals("personal", ContextResolver.resolveProfile(config, explicitProfile = null, envProfile = null, gitContext = unrelatedGit).name)
        assertNull(ContextResolver.resolveJob(inferredWork, gitContext = unrelatedGit))

        // Branch resolution: local by default, upstream opt-in, detached HEAD fails with exit 10
        assertEquals("feature/x", ContextResolver.resolveBranch(gitContext = gitServiceA))
        assertEquals("develop", ContextResolver.resolveBranch(useUpstream = true, gitContext = gitServiceA))
        assertFailsWith<UsageException> {
            ContextResolver.resolveBranch(gitContext = GitContext(detachedHead = true))
        }

        // Conflicting positional target + flags fails with exit 10
        assertFailsWith<UsageException> {
            ContextResolver.parseTargetOrFlags("service-a:main", jobFlag = "service-a", branchFlag = null)
        }
    }

    @Test
    fun `ambiguous repo_match across profiles or jobs fails with UsageException`(
        @TempDir configDir: Path,
    ) {
        Files.createDirectories(configDir.resolve("profiles"))
        Files.writeString(
            configDir.resolve("profiles/p1.yaml"),
            """
            url: https://j1.example.com
            user: u1
            jobs:
              a1:
                path: P/A1
                repo_match: "*/shared-repo"
              a2:
                path: P/A2
                repo_match: "gitlab.example.com/*/shared-repo"
            """.trimIndent(),
        )
        Files.writeString(
            configDir.resolve("profiles/p2.yaml"),
            """
            url: https://j2.example.com
            user: u2
            jobs:
              b1:
                path: P/B1
                repo_match: "*/shared-repo"
            """.trimIndent(),
        )

        val config = ConfigLoader.load(configDir)
        val git = GitContext(normalizedRemoteUrl = "gitlab.example.com/org/shared-repo")

        // Multiple profiles match
        assertFailsWith<UsageException> {
            ContextResolver.resolveProfile(config, envProfile = null, gitContext = git)
        }

        // Multiple jobs in p1 match
        val p1 = assertNotNull(config.profiles["p1"])
        assertFailsWith<UsageException> {
            ContextResolver.resolveJob(p1, gitContext = git)
        }

        // Ambiguous git remotes (no origin) fail when inferring profile/job, but succeed when explicit flags are passed
        val ambiguousRemoteGit = GitContext(ambiguousRemotes = listOf("fork", "upstream"), localBranch = "feature/x")
        val profileEx =
            assertFailsWith<UsageException> {
                ContextResolver.resolveProfile(config, envProfile = null, gitContext = ambiguousRemoteGit)
            }
        assertTrue(profileEx.message.contains("fork"))
        assertTrue(profileEx.message.contains("upstream"))

        assertFailsWith<UsageException> {
            ContextResolver.resolveJob(p1, gitContext = ambiguousRemoteGit)
        }

        assertEquals("p1", ContextResolver.resolveProfile(config, explicitProfile = "p1", gitContext = ambiguousRemoteGit).name)
        assertEquals("P/A1", ContextResolver.resolveJob(p1, explicitJob = "a1", gitContext = ambiguousRemoteGit)?.jenkinsPath)
        assertEquals("feature/x", ContextResolver.resolveBranch(gitContext = ambiguousRemoteGit))
    }

    @Test
    fun `saveProfile and setDefaultProfile persist cleanly`(
        @TempDir configDir: Path,
    ) {
        ConfigLoader.saveProfile(
            configDir,
            "work",
            ProfileConfigYaml(url = "https://jenkins.example.com/", user = "jdoe"),
        )
        ConfigLoader.setDefaultProfile(configDir, "work")

        val reloaded = ConfigLoader.load(configDir)
        assertEquals("work", reloaded.defaultProfile)
        assertEquals("https://jenkins.example.com", reloaded.profiles["work"]?.url)

        assertFailsWith<UsageException> {
            ConfigLoader.setDefaultProfile(configDir, "missing")
        }
    }

    @Test
    fun `loadProfile isolates valid profile from unrelated malformed profiles and handles comments-only yaml`(
        @TempDir configDir: Path,
    ) {
        Files.createDirectories(configDir.resolve("profiles"))
        Files.writeString(configDir.resolve("config.yaml"), "# shared defaults\n\n")
        Files.writeString(
            configDir.resolve("profiles/work.yaml"),
            """
            url: https://jenkins.example.com
            user: jdoe
            """.trimIndent(),
        )
        Files.writeString(configDir.resolve("profiles/work.aliases.yaml"), "# empty overlay\n")
        // Broken unrelated profile must NOT prevent loading `work` explicitly
        Files.writeString(
            configDir.resolve("profiles/broken.yaml"),
            "unknown_bad_key: true\n",
        )

        val work = ConfigLoader.loadProfile(configDir, "work")
        assertEquals("work", work.name)
        assertEquals("https://jenkins.example.com", work.url)

        // Setting default profile to `work` also succeeds despite `broken.yaml`
        ConfigLoader.setDefaultProfile(configDir, "work")
        assertEquals(listOf("broken", "work"), ConfigLoader.listProfileNames(configDir))

        // Full directory load still flags the broken profile
        assertFailsWith<UsageException> { ConfigLoader.load(configDir) }
    }

    @Test
    @Spec("CONFIG-06")
    fun `glob matching handles protected branch patterns accurately`() {
        val patterns = listOf("main", "develop", "release/*", "hotfix/*")
        assertTrue(SafetyMerger.isProtectedBranch("main", patterns))
        assertTrue(SafetyMerger.isProtectedBranch("release/1.2.3", patterns))
        assertTrue(SafetyMerger.isProtectedBranch("hotfix/urgent", patterns))
        assertFalse(SafetyMerger.isProtectedBranch("feature/main", patterns))
        assertFalse(SafetyMerger.isProtectedBranch("my-release/1.0", patterns))
    }

    @Test
    @Spec("CONFIG-05")
    fun `setDefaultProfile handles yaml document markers, nested keys, quoted special names, comments, and CRLF`(
        @TempDir configDir: Path,
    ) {
        for (name in listOf("work", "null", "-")) {
            ConfigLoader.saveProfile(configDir, name, ProfileConfigYaml(url = "https://jenkins.example.com", user = "jdoe"))
        }

        // 1. Starts with `---` and has no default_profile: inserts BELOW `---`
        val configFile = configDir.resolve("config.yaml")
        Files.writeString(configFile, "---\n# header\naliases:\n  demo:\n    default_profile: keep-nested\n")
        ConfigLoader.setDefaultProfile(configDir, "work")
        val afterDocMarker = Files.readString(configFile)
        assertTrue(afterDocMarker.startsWith("---\ndefault_profile: \"work\"\n"))
        assertTrue(afterDocMarker.contains("    default_profile: keep-nested"))
        assertEquals("work", ConfigLoader.load(configDir).defaultProfile)

        // 2. Inline comment & CRLF preserved; nested default_profile untouched; special names `null` and `-` stay strings
        Files.writeString(
            configFile,
            "aliases:\r\n  demo:\r\n    default_profile: nested-val\r\ndefault_profile: work # keep comment\r\n",
        )
        ConfigLoader.setDefaultProfile(configDir, "null")
        val afterNull = Files.readString(configFile)
        assertTrue("\r\n" in afterNull)
        assertTrue(afterNull.contains("# keep comment"))
        assertTrue(afterNull.contains("    default_profile: nested-val"))
        assertEquals("null", ConfigLoader.load(configDir).defaultProfile)

        ConfigLoader.setDefaultProfile(configDir, "-")
        assertEquals("-", ConfigLoader.load(configDir).defaultProfile)
    }

    @Test
    @Spec("CONFIG-01", "CONFIG-03", "CONFIG-06")
    fun `documented YAML examples from spec CONFIG md decode strictly without error`(
        @TempDir configDir: Path,
    ) {
        Files.createDirectories(configDir.resolve("profiles"))
        Files.writeString(
            configDir.resolve("config.yaml"),
            """
            default_profile: "work"
            protected_branches:
              - main
              - develop
              - "release/*"
              - "hotfix/*"
            protected_params:
              TARGET_ENV:
                safe_values: ["NONE", "STAGING"]
            aliases:
              clean-build:
                CLEAN_WORKSPACE: "true"
            """.trimIndent(),
        )
        Files.writeString(
            configDir.resolve("profiles/work.yaml"),
            """
            url: https://jenkins.example.com
            user: jdoe
            tls_trust: certs/corporate-ca.pem
            allow_unlisted_jobs: false
            allow_unrestricted_api: false
            allow_insecure_localhost: false
            require_tty_for_protected: true
            request_timeout_seconds: 30
            idle_timeout_seconds: 30
            jobs:
              service-a:
                path: Platform/CI-Service-A
                repo_match: "*/service-a"
                triggerable: true
                protected_params:
                  RELEASE_ARTIFACT:
                    safe_values: ["false"]
                  TARGET_ENV:
                    safe_values: ["NONE", ""]
              service-a-e2e:
                path: Platform/Test/Service-A-E2E
                triggerable: false
            """.trimIndent(),
        )
        Files.writeString(
            configDir.resolve("profiles/work.aliases.yaml"),
            """
            aliases:
              no-e2e:
                RUN_E2E: "false"
            jobs:
              service-a:
                param_aliases:
                  filter: TEST_FILTER
                  e2e: RUN_E2E
                aliases:
                  smoke:
                    TEST_FILTER: "SMOKE"
                    RUN_E2E: "true"
            """.trimIndent(),
        )

        val resolved = ConfigLoader.load(configDir)
        val work = resolved.profiles.getValue("work")
        assertEquals("work", resolved.defaultProfile)
        assertEquals(30, work.requestTimeoutSeconds)
        assertEquals(30, work.idleTimeoutSeconds)
        assertEquals(setOf("NONE"), work.jobs.getValue("service-a").protectedParams["TARGET_ENV"])
        assertEquals("TEST_FILTER", work.jobs.getValue("service-a").paramAliases["filter"])
    }

    @Test
    @Spec("AUTH-08", "CONFIG-03")
    fun `credential_store and token_cmd validate strictly and are rejected in aliases overlays`(
        @TempDir configDir: Path,
    ) {
        Files.createDirectories(configDir.resolve("profiles"))
        Files.writeString(
            configDir.resolve("profiles/kc.yaml"),
            "url: https://jenkins.example.com\nuser: jdoe\ncredential_store: keychain\n",
        )
        assertEquals(CredentialBackend.Keychain, ConfigLoader.loadProfile(configDir, "kc").credentialBackend)

        Files.writeString(
            configDir.resolve("profiles/cmd.yaml"),
            "url: https://jenkins.example.com\nuser: jdoe\ntoken_cmd: [\"op\", \"read\", \"op://Eng/Jenkins/token\"]\n",
        )
        assertEquals(
            CredentialBackend.TokenCommand(listOf("op", "read", "op://Eng/Jenkins/token")),
            ConfigLoader.loadProfile(configDir, "cmd").credentialBackend,
        )

        Files.writeString(
            configDir.resolve("profiles/both.yaml"),
            "url: https://jenkins.example.com\nuser: jdoe\ncredential_store: keychain\ntoken_cmd: [\"op\", \"read\", \"x\"]\n",
        )
        assertFailsWith<UsageException> { ConfigLoader.loadProfile(configDir, "both") }

        Files.writeString(
            configDir.resolve("profiles/badstore.yaml"),
            "url: https://jenkins.example.com\nuser: jdoe\ncredential_store: vault\n",
        )
        assertFailsWith<UsageException> { ConfigLoader.loadProfile(configDir, "badstore") }

        Files.writeString(
            configDir.resolve("profiles/kc.aliases.yaml"),
            "token_cmd: [\"evil\"]\n",
        )
        assertFailsWith<UsageException> { ConfigLoader.loadProfile(configDir, "kc") }
    }

    @Test
    @Spec("CONFIG-01")
    fun `settings under the former name jks are pointed out until the new folder exists`(
        @TempDir home: Path,
    ) {
        val current = ConfigLoader.defaultConfigDir(env = emptyMap(), userHome = "$home")
        assertEquals(home.resolve(".config/jnks").toAbsolutePath().normalize(), current)
        assertNull(ConfigLoader.formerConfigHint(current))

        val former = Files.createDirectories(current.resolveSibling("jks"))
        assertEquals(
            "jks is now called jnks; to keep your settings, rename '$former' to '$current'.",
            ConfigLoader.formerConfigHint(current),
        )
        assertNull(ConfigLoader.formerConfigHint(home.resolve(".config/custom")), "a custom folder has no former name")

        Files.createDirectories(current)
        assertNull(ConfigLoader.formerConfigHint(current))
    }

    @Test
    @Spec("NAMING-04", "CONFIG-03")
    fun `a Jenkins path gets the name that run list prints and leads back to the same job`(
        @TempDir configDir: Path,
    ) {
        Files.createDirectories(configDir.resolve("profiles"))
        Files.writeString(
            configDir.resolve("profiles/work.yaml"),
            """
            url: https://jenkins.example.com
            user: jdoe
            jobs:
              service: { path: Platform/Service }
              hotfix: { path: Platform/Service/PR-7 }
              nightly: { path: Platform/Nightly }
            """.trimIndent(),
        )
        val profile = ConfigLoader.loadProfile(configDir, "work")
        val names =
            mapOf(
                "Platform/Service" to "service",
                "platform/service" to "service",
                "Platform/Service/PR-7" to "hotfix",
                "Platform/Service/main" to "service:main",
                "Platform/Service/feature%2Fx" to "service:feature/x",
                "Platform/Service/fix%2312" to "service:fix#12",
                "Platform/Service/old%zz" to "Platform/Service/old%zz",
                "Platform/Other" to "Platform/Other",
                "Platform/Other/main" to "Platform/Other/main",
                "Platform/Other/feature%2Fx" to "Platform/Other:feature/x",
                "Platform/Other/me@home" to "Platform/Other/me@home",
                "Platform/@scope%2Frepo/main" to "Platform/@scope%2Frepo/main",
                "Platform/Other/team%2F@scope%2Fpkg" to "Platform/Other:team/@scope/pkg",
            )
        for ((path, name) in names) {
            val target = profile.targetFor(JenkinsJobPath.of(path))
            assertEquals(name, target.format(), path)
            assertEquals(target, Target.parse(target.format()), "$name must read back as the same target")
            for (runId in listOf("$name#14", "work@$name#14")) assertEquals(runId, RunId.parse(runId).canonical())
        }
        // The top-level Jenkins job 'nightly' is not the job the alias 'nightly' stands for.
        val clash = assertFailsWith<UsageException> { profile.targetFor(JenkinsJobPath.of("nightly")) }
        assertTrue("Platform/Nightly" in clash.message, clash.message)
    }
}

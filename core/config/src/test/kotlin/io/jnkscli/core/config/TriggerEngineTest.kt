package io.jnkscli.core.config

import io.jnkscli.core.model.Origin
import io.jnkscli.core.model.ParameterDefinition
import io.jnkscli.core.model.SafetyException
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.UsageException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TriggerEngineTest {
    private fun baseProfile(
        allowUnlistedJobs: Boolean = false,
        requireTtyForProtected: Boolean = true,
    ): ResolvedProfileConfig {
        val job =
            ResolvedJobConfig(
                alias = "service-a",
                path = "Platform/CI-Service-A",
                repoMatch = "*/service-a",
                triggerable = true,
                protectedBranches = setOf("main", "develop", "release/*"),
                protectedParams =
                    mapOf(
                        "TARGET_ENV" to setOf("NONE", "STAGING"),
                        "DEPLOY" to setOf("false"),
                    ),
                paramAliases = mapOf("e2e" to "RUN_E2E", "env" to "TARGET_ENV", "filter" to "TEST_FILTER"),
                aliases =
                    mapOf(
                        "smoke" to mapOf("TEST_FILTER" to "SMOKE", "RUN_E2E" to "true"),
                        "fast" to mapOf("e2e" to "false", "filter" to "UNIT"),
                    ),
                paramAliasSources = mapOf("e2e" to AliasSource.JOB_OVERLAY, "env" to AliasSource.JOB),
                aliasSources = mapOf("smoke" to AliasSource.JOB_OVERLAY, "fast" to AliasSource.JOB),
            )
        val readOnlyJob =
            ResolvedJobConfig(
                alias = "service-a-e2e",
                path = "Platform/Test/Service-A-E2E",
                triggerable = false,
                protectedBranches = setOf("main"),
            )
        return ResolvedProfileConfig(
            name = "work",
            url = "https://jenkins.example.com",
            origin = Origin.parse("https://jenkins.example.com"),
            user = "jdoe",
            allowUnlistedJobs = allowUnlistedJobs,
            requireTtyForProtected = requireTtyForProtected,
            protectedBranches = setOf("main", "develop", "release/*"),
            protectedParams = mapOf("TARGET_ENV" to setOf("NONE", "STAGING")),
            aliases =
                mapOf(
                    "clean-build" to mapOf("CLEAN_WORKSPACE" to "true"),
                    "smoke" to mapOf("TEST_FILTER" to "PROFILE_SMOKE"),
                ),
            aliasSources =
                mapOf(
                    "clean-build" to AliasSource.GLOBAL,
                    "smoke" to AliasSource.PROFILE,
                ),
            jobs = mapOf("service-a" to job, "service-a-e2e" to readOnlyJob),
        )
    }

    private fun sampleDefinitions(): List<ParameterDefinition> =
        listOf(
            ParameterDefinition(name = "TEST_FILTER", type = "StringParameterDefinition", defaultValue = "ALL"),
            ParameterDefinition(name = "RUN_E2E", type = "BooleanParameterDefinition", defaultValue = "false"),
            ParameterDefinition(
                name = "TARGET_ENV",
                type = "ChoiceParameterDefinition",
                defaultValue = "NONE",
                choices = listOf("NONE", "STAGING", "PROD"),
            ),
            ParameterDefinition(name = "DEPLOY", type = "BooleanParameterDefinition", defaultValue = "false"),
            ParameterDefinition(name = "CLEAN_WORKSPACE", type = "BooleanParameterDefinition", defaultValue = "false"),
        )

    @Test
    @Spec("TRIGGER-02")
    fun `alias expansion obeys job over profile, later alias over earlier, and explicit param over aliases`() {
        val profile = baseProfile()
        val job = profile.jobs.getValue("service-a")

        val expanded =
            AliasExpander.expand(
                profile = profile,
                job = job,
                aliases = listOf("clean-build", "smoke", "fast"),
                explicitParams = AliasExpander.parseParamSpecs(listOf("e2e=true", "TEST_FILTER=CUSTOM")),
            )

        assertEquals(
            mapOf(
                "CLEAN_WORKSPACE" to "true",
                "TEST_FILTER" to "CUSTOM",
                "RUN_E2E" to "true",
            ),
            expanded,
        )
        // Mixing canonical name in alias (`RUN_E2E: true`) and param alias in -p (`e2e=false`)
        val overridden =
            AliasExpander.expand(
                profile = profile,
                job = job,
                aliases = listOf("smoke"),
                explicitParams = AliasExpander.parseParamSpecs(listOf("e2e=false")),
            )
        assertEquals("false", overridden["RUN_E2E"])
        assertEquals("SMOKE", overridden["TEST_FILTER"])
    }

    @Test
    @Spec("TRIGGER-02")
    fun `unknown alias and malformed param specs fail with usage exception`() {
        val profile = baseProfile()
        val job = profile.jobs.getValue("service-a")

        assertFailsWith<UsageException> {
            AliasExpander.expand(profile, job, aliases = listOf("does-not-exist"))
        }
        assertFailsWith<UsageException> {
            AliasExpander.parseParamSpecs(listOf("NO_EQUALS_SIGN"))
        }
        assertFailsWith<UsageException> {
            AliasExpander.parseParamSpecs(listOf("=value"))
        }
        // Empty value is legal (e.g. TARGET_ENV=)
        val parsedEmpty = AliasExpander.parseParamSpecs(listOf("TARGET_ENV="))
        assertEquals(listOf("TARGET_ENV" to ""), parsedEmpty)
    }

    @Test
    @Spec("TRIGGER-02", "CONFIG-01", "CONFIG-05")
    fun `config loader preserves alias sources and reads default_profile in isolation`(
        @TempDir tempDir: Path,
    ) {
        Files.writeString(
            tempDir.resolve("config.yaml"),
            """
            default_profile: "work"
            aliases:
              shared:
                CLEAN: "true"
            """.trimIndent(),
        )
        val profilesDir = Files.createDirectories(tempDir.resolve("profiles"))
        Files.writeString(
            profilesDir.resolve("work.yaml"),
            """
            url: https://jenkins.example.com
            user: jdoe
            aliases:
              shared:
                CLEAN: "profile-override"
            jobs:
              svc:
                path: Platform/Svc
                param_aliases:
                  e2e: RUN_E2E
                aliases:
                  smoke:
                    e2e: "true"
            """.trimIndent(),
        )
        Files.writeString(
            profilesDir.resolve("work.aliases.yaml"),
            """
            jobs:
              svc:
                aliases:
                  smoke:
                    e2e: "false"
            """.trimIndent(),
        )
        // Broken unrelated profile must not affect readDefaultProfile
        Files.writeString(profilesDir.resolve("broken.yaml"), "unknown_key: boom\n")

        assertEquals("work", ConfigLoader.readDefaultProfile(tempDir))
        val work = ConfigLoader.loadProfile(tempDir, "work")
        val svc = work.jobs.getValue("svc")
        val listed = AliasExpander.listAliases(work, svc).associateBy { it.name }
        assertEquals(AliasSource.PROFILE, listed.getValue("shared").source)
        assertEquals(AliasSource.JOB_OVERLAY, listed.getValue("smoke").source)
        assertEquals(mapOf("RUN_E2E" to "false"), listed.getValue("smoke").expandedParams)
    }

    @Test
    @Spec("CONFIG-05")
    fun `readDefaultProfile returns null when config yaml missing or unset`(
        @TempDir tempDir: Path,
    ) {
        assertNull(ConfigLoader.readDefaultProfile(tempDir))
        Files.writeString(tempDir.resolve("config.yaml"), "# comment only\n")
        assertNull(ConfigLoader.readDefaultProfile(tempDir))
    }

    @Test
    @Spec("TRIGGER-03")
    fun `preflight rejects unknown parameters, invalid choices, and parameterized unbuilt branches`() {
        val profile = baseProfile()
        val job = profile.jobs.getValue("service-a")

        val unknownErr =
            assertFailsWith<UsageException> {
                TriggerSafetyEvaluator.evaluate(
                    TriggerEvaluationRequest(
                        profile = profile,
                        configuredJob = job,
                        jenkinsJobPath = job.path,
                        effectiveBranch = "feature/ok",
                        parameterDefinitions = sampleDefinitions(),
                        requestedParams = mapOf("TYPO_PARAM" to "1"),
                    ),
                )
            }
        assertTrue(unknownErr.message.contains("requires one build"))

        val choiceErr =
            assertFailsWith<UsageException> {
                TriggerSafetyEvaluator.evaluate(
                    TriggerEvaluationRequest(
                        profile = profile,
                        configuredJob = job,
                        jenkinsJobPath = job.path,
                        effectiveBranch = "feature/ok",
                        parameterDefinitions = sampleDefinitions(),
                        requestedParams = mapOf("TARGET_ENV" to "QA"),
                    ),
                )
            }
        assertTrue(choiceErr.message.contains("Allowed choices"))

        // Unbuilt branch with params fails exit 10
        assertFailsWith<UsageException> {
            TriggerSafetyEvaluator.evaluate(
                TriggerEvaluationRequest(
                    profile = profile,
                    configuredJob = job,
                    jenkinsJobPath = job.path,
                    effectiveBranch = "feature/new-branch",
                    parameterDefinitions = emptyList(),
                    requestedParams = mapOf("RUN_E2E" to "true"),
                ),
            )
        }

        // Unbuilt branch bare start succeeds with protected_params warning and uses POST /build
        val bareUnbuilt =
            TriggerSafetyEvaluator.evaluate(
                TriggerEvaluationRequest(
                    profile = profile,
                    configuredJob = job,
                    jenkinsJobPath = job.path,
                    effectiveBranch = "feature/new-branch",
                    parameterDefinitions = emptyList(),
                    requestedParams = emptyMap(),
                ),
            )
        assertFalse(bareUnbuilt.useBuildWithParameters)
        assertTrue(bareUnbuilt.warnings.any { it.contains("protected_params cannot be verified") })
    }

    @Test
    @Spec("TRIGGER-06")
    fun `a branch passed as a parameter to a plain job is guarded only by protected_params`() {
        val guarded = baseProfile(requireTtyForProtected = true)
        val job = guarded.jobs.getValue("service-a").copy(protectedBranches = setOf("main"), protectedParams = emptyMap())

        fun start(configuredJob: ResolvedJobConfig) =
            TriggerSafetyEvaluator.evaluate(
                TriggerEvaluationRequest(
                    profile = guarded,
                    configuredJob = configuredJob,
                    jenkinsJobPath = configuredJob.path,
                    effectiveBranch = null,
                    parameterDefinitions = listOf(ParameterDefinition(name = "BRANCH", type = "StringParameterDefinition", defaultValue = "develop")),
                    requestedParams = mapOf("BRANCH" to "main"),
                ),
            )

        assertTrue(start(job).protectedViolations.isEmpty())
        val refusal = assertFailsWith<SafetyException> { start(job.copy(protectedParams = mapOf("BRANCH" to setOf("develop")))) }
        assertTrue(refusal.message.contains("'BRANCH'='main'"), refusal.message)
    }

    @Test
    @Spec("TRIGGER-06")
    fun `protected branch, effective default param violation, MR source branch, and TTY gate enforce exit 13`() {
        val profile = baseProfile(requireTtyForProtected = true)
        val job = profile.jobs.getValue("service-a")

        // Protected branch refused without --allow-protected
        assertFailsWith<SafetyException> {
            TriggerSafetyEvaluator.evaluate(
                TriggerEvaluationRequest(
                    profile = profile,
                    configuredJob = job,
                    jenkinsJobPath = job.path,
                    effectiveBranch = "release/2.0",
                    parameterDefinitions = sampleDefinitions(),
                ),
            )
        }

        // Protected param violated via explicit value
        assertFailsWith<SafetyException> {
            TriggerSafetyEvaluator.evaluate(
                TriggerEvaluationRequest(
                    profile = profile,
                    configuredJob = job,
                    jenkinsJobPath = job.path,
                    effectiveBranch = "feature/x",
                    parameterDefinitions = sampleDefinitions(),
                    requestedParams = mapOf("TARGET_ENV" to "PROD"),
                ),
            )
        }

        // Protected param violated by live Jenkins DEFAULT (not even passed on CLI!)
        val unsafeDefaultDefs =
            sampleDefinitions().map {
                if (it.name == "DEPLOY") it.copy(defaultValue = "true") else it
            }
        assertFailsWith<SafetyException> {
            TriggerSafetyEvaluator.evaluate(
                TriggerEvaluationRequest(
                    profile = profile,
                    configuredJob = job,
                    jenkinsJobPath = job.path,
                    effectiveBranch = "feature/x",
                    parameterDefinitions = unsafeDefaultDefs,
                ),
            )
        }

        // MR/PR with safe source branch targeting main is ALLOWED
        val allowedMr =
            TriggerSafetyEvaluator.evaluate(
                TriggerEvaluationRequest(
                    profile = profile,
                    configuredJob = job,
                    jenkinsJobPath = job.path,
                    effectiveBranch = "feature/my-pr",
                    isChangeRequest = true,
                    changeRequestSourceKnown = true,
                    parameterDefinitions = sampleDefinitions(),
                ),
            )
        assertTrue(allowedMr.useBuildWithParameters)
        assertTrue(allowedMr.protectedViolations.isEmpty())

        // MR/PR with unknown source branch warns and requires --allow-protected
        assertFailsWith<SafetyException> {
            TriggerSafetyEvaluator.evaluate(
                TriggerEvaluationRequest(
                    profile = profile,
                    configuredJob = job,
                    jenkinsJobPath = job.path,
                    effectiveBranch = null,
                    isChangeRequest = true,
                    changeRequestSourceKnown = false,
                    parameterDefinitions = sampleDefinitions(),
                ),
            )
        }

        // --allow-protected without TTY fails when require_tty_for_protected = true
        assertFailsWith<SafetyException> {
            TriggerSafetyEvaluator.evaluate(
                TriggerEvaluationRequest(
                    profile = profile,
                    configuredJob = job,
                    jenkinsJobPath = job.path,
                    effectiveBranch = "main",
                    parameterDefinitions = sampleDefinitions(),
                    allowProtected = true,
                    hasInteractiveTty = false,
                ),
            )
        }

        // --allow-protected WITH TTY passes evaluation and flags requiresTtyConfirmation = true
        val withTty =
            TriggerSafetyEvaluator.evaluate(
                TriggerEvaluationRequest(
                    profile = profile,
                    configuredJob = job,
                    jenkinsJobPath = job.path,
                    effectiveBranch = "main",
                    parameterDefinitions = sampleDefinitions(),
                    allowProtected = true,
                    hasInteractiveTty = true,
                ),
            )
        assertTrue(withTty.requiresTtyConfirmation)
        assertEquals(1, withTty.protectedViolations.size)
    }

    @Test
    @Spec("TRIGGER-07")
    fun `unlisted jobs and triggerable false jobs are refused with exit 13`() {
        val strictProfile = baseProfile(allowUnlistedJobs = false)
        assertFailsWith<SafetyException> {
            TriggerSafetyEvaluator.evaluate(
                TriggerEvaluationRequest(
                    profile = strictProfile,
                    configuredJob = null,
                    jenkinsJobPath = "Other/Unlisted",
                    parameterDefinitions = emptyList(),
                ),
            )
        }

        val readOnlyJob = strictProfile.jobs.getValue("service-a-e2e")
        assertFailsWith<SafetyException> {
            TriggerSafetyEvaluator.evaluate(
                TriggerEvaluationRequest(
                    profile = strictProfile,
                    configuredJob = readOnlyJob,
                    jenkinsJobPath = readOnlyJob.path,
                    parameterDefinitions = emptyList(),
                ),
            )
        }

        // With allow_unlisted_jobs = true, unlisted job is permitted (subject to profile guards)
        val openProfile = baseProfile(allowUnlistedJobs = true)
        val ok =
            TriggerSafetyEvaluator.evaluate(
                TriggerEvaluationRequest(
                    profile = openProfile,
                    configuredJob = null,
                    jenkinsJobPath = "Other/Unlisted",
                    effectiveBranch = "feature/safe",
                    parameterDefinitions = emptyList(),
                ),
            )
        assertFalse(ok.useBuildWithParameters)
    }

    @Test
    @Spec("TRIGGER-06", "TRIGGER-03", "TRIGGER-07")
    fun `password params redact secrets, fail closed when protected default is masked, and MR blank branch fails closed`() {
        val profile = baseProfile(requireTtyForProtected = false)
        val job =
            profile.jobs.getValue("service-a").copy(
                protectedParams = mapOf("SECRET_KEY" to setOf("", "SAFE_TOKEN")),
            )
        val defs =
            listOf(
                ParameterDefinition(name = "SECRET_KEY", type = "PasswordParameterDefinition", isPassword = true),
                ParameterDefinition(name = "RUN_E2E", type = "BooleanParameterDefinition", defaultValue = "false"),
            )

        // H1: protected password parameter with masked server-side default (omitted from CLI) fails closed even if "" is safe
        assertFailsWith<SafetyException> {
            TriggerSafetyEvaluator.evaluate(
                TriggerEvaluationRequest(
                    profile = profile,
                    configuredJob = job,
                    jenkinsJobPath = job.path,
                    effectiveBranch = "feature/safe",
                    parameterDefinitions = defs,
                    requestedParams = emptyMap(),
                ),
            )
        }

        // H1: explicit unsafe password value is redacted in SafetyException message
        val unsafeSecretErr =
            assertFailsWith<SafetyException> {
                TriggerSafetyEvaluator.evaluate(
                    TriggerEvaluationRequest(
                        profile = profile,
                        configuredJob = job,
                        jenkinsJobPath = job.path,
                        effectiveBranch = "feature/safe",
                        parameterDefinitions = defs,
                        requestedParams = mapOf("SECRET_KEY" to "super-secret-prod-val"),
                    ),
                )
            }
        assertFalse(unsafeSecretErr.message.contains("super-secret-prod-val"))
        assertTrue(unsafeSecretErr.message.contains("<redacted>"))

        // H1: TriggerEvaluationResult.toString() and redactedEffectiveParams() redact passwords
        val allowedRes =
            TriggerSafetyEvaluator.evaluate(
                TriggerEvaluationRequest(
                    profile = profile,
                    configuredJob = job,
                    jenkinsJobPath = job.path,
                    effectiveBranch = "feature/safe",
                    parameterDefinitions = defs,
                    requestedParams = mapOf("SECRET_KEY" to "SAFE_TOKEN"),
                ),
            )
        assertFalse(allowedRes.toString().contains("SAFE_TOKEN"))
        assertEquals("<redacted>", allowedRes.redactedEffectiveParams()["SECRET_KEY"])
        assertEquals("SAFE_TOKEN", allowedRes.effectiveParams["SECRET_KEY"])

        // H4: isChangeRequest=true with null/blank targetBranch fails closed even if changeRequestSourceKnown=true
        assertFailsWith<SafetyException> {
            TriggerSafetyEvaluator.evaluate(
                TriggerEvaluationRequest(
                    profile = profile,
                    configuredJob = job,
                    jenkinsJobPath = job.path,
                    effectiveBranch = "   ",
                    isChangeRequest = true,
                    changeRequestSourceKnown = true,
                    parameterDefinitions = emptyList(),
                ),
            )
        }

        // L1: invalid boolean value rejected pre-flight
        assertFailsWith<UsageException> {
            TriggerSafetyEvaluator.evaluate(
                TriggerEvaluationRequest(
                    profile = profile,
                    configuredJob = job,
                    jenkinsJobPath = job.path,
                    effectiveBranch = "feature/safe",
                    parameterDefinitions = defs,
                    requestedParams = mapOf("RUN_E2E" to "yes", "SECRET_KEY" to "SAFE_TOKEN"),
                ),
            )
        }
    }
}

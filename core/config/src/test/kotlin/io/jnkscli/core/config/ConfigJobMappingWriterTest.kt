package io.jnkscli.core.config

import io.jnkscli.core.io.FileIo
import io.jnkscli.core.model.Spec
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConfigJobMappingWriterTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    @Spec("CONFIG-07", "CONFIG-01")
    fun `inserts new job mapping with triggerable false while preserving comments and sibling overrides`() {
        val profilesDir = Files.createDirectories(tempDir.resolve("profiles"))
        val workFile = profilesDir.resolve("work.yaml")
        val initial =
            """
            # Company Jenkins profile
            url: https://jenkins.example.com
            user: jdoe
            protected_branches:
              - main
            jobs:
              # Existing deploy job must stay untouched
              deploy:
                path: Platform/Deploy
                triggerable: true
                protected_params:
                  TARGET_ENV:
                    safe_values: ["STAGING"]
            """.trimIndent() + "\n"
        Files.writeString(workFile, initial)

        ConfigLoader.upsertJobMapping(
            configDir = tempDir,
            profileName = "work",
            alias = "service-a",
            jobPath = "Platform/CI-Service-A",
            repoMatch = "*/service-a",
        )

        val updatedText = FileIo.readUtf8(workFile)
        assertTrue(updatedText.contains("# Company Jenkins profile"))
        assertTrue(updatedText.contains("# Existing deploy job must stay untouched"))
        assertTrue(updatedText.contains("triggerable: false"))

        val decoded = ConfigLoader.readProfileYaml(tempDir, "work")
        assertEquals(true, decoded.jobs.getValue("deploy").triggerable)
        assertEquals("Platform/CI-Service-A", decoded.jobs.getValue("service-a").path)
        assertEquals("*/service-a", decoded.jobs.getValue("service-a").repoMatch)
        assertEquals(false, decoded.jobs.getValue("service-a").triggerable)
    }

    @Test
    @Spec("CONFIG-07")
    fun `appends jobs section when missing, expands empty map, and preserves triggerable on update`() {
        val profilesDir = Files.createDirectories(tempDir.resolve("profiles"))

        // 1. Missing jobs section with CRLF line endings
        val noJobs = profilesDir.resolve("nojobs.yaml")
        Files.writeString(noJobs, "# header\r\nurl: https://jenkins.example.com\r\nuser: jdoe\r\n")
        ConfigLoader.upsertJobMapping(tempDir, "nojobs", "svc", "Platform/Svc", repoMatch = null)
        val noJobsText = FileIo.readUtf8(noJobs)
        assertTrue(noJobsText.contains("\r\n"))
        assertTrue(noJobsText.contains("# header"))
        val noJobsDecoded = ConfigLoader.readProfileYaml(tempDir, "nojobs")
        assertEquals(false, noJobsDecoded.jobs.getValue("svc").triggerable)
        assertNull(noJobsDecoded.jobs.getValue("svc").repoMatch)

        // 2. Empty inline `jobs: {}`
        val emptyJobs = profilesDir.resolve("empty.yaml")
        Files.writeString(emptyJobs, "url: https://jenkins.example.com\nuser: jdoe\njobs: {} # placeholder\n")
        ConfigLoader.upsertJobMapping(tempDir, "empty", "svc", "Platform/Svc", repoMatch = "*/svc")
        val emptyText = FileIo.readUtf8(emptyJobs)
        assertTrue(emptyText.contains("# placeholder"))
        assertFalse(emptyText.contains("jobs: {}"))
        assertEquals("*/svc", ConfigLoader.readProfileYaml(tempDir, "empty").jobs.getValue("svc").repoMatch)

        // 3. Updating existing job preserves triggerable: true and clears repo_match when null
        val existingFile = profilesDir.resolve("update.yaml")
        Files.writeString(
            existingFile,
            """
            url: https://jenkins.example.com
            user: jdoe
            jobs:
              svc:
                path: Old/Path # keep comment
                repo_match: "*/old"
                triggerable: true
                protected_branches:
                  - "prod/*"
            """.trimIndent() + "\n",
        )
        ConfigLoader.upsertJobMapping(tempDir, "update", "svc", "New/Path", repoMatch = null)
        val updatedText = FileIo.readUtf8(existingFile)
        assertTrue(updatedText.contains("# keep comment"))
        val updatedDecoded = ConfigLoader.readProfileYaml(tempDir, "update")
        val svc = updatedDecoded.jobs.getValue("svc")
        assertEquals("New/Path", svc.path)
        assertNull(svc.repoMatch)
        assertEquals(true, svc.triggerable)
        assertEquals(listOf("prod/*"), svc.protectedBranches)
    }

    @Test
    @Spec("CONFIG-07")
    fun `handles hash in quoted values, YAML keyword aliases, 4-space indent, empty spaced map, and BOM`() {
        val profilesDir = Files.createDirectories(tempDir.resolve("profiles"))

        // 1. `#` inside quoted path/repo_match must not split into a fake comment
        val hashFile = profilesDir.resolve("hash.yaml")
        Files.writeString(
            hashFile,
            "\uFEFFurl: https://jenkins.example.com\nuser: jdoe\njobs:\n  svc:\n    path: \"Team/C#Service\"\n    repo_match: \"*/foo#bar\"\n    triggerable: true\n",
        )
        ConfigLoader.upsertJobMapping(tempDir, "hash", "svc", "Team/New#Service", repoMatch = "*/new#repo")
        val hashText = FileIo.readUtf8(hashFile)
        assertTrue(hashText.startsWith("\uFEFF"))
        assertFalse(hashText.contains(" #Service"))
        assertEquals(1, Regex("#Service").findAll(hashText).count())
        val hashDecoded = ConfigLoader.readProfileYaml(tempDir, "hash").jobs.getValue("svc")
        assertEquals("Team/New#Service", hashDecoded.path)
        assertEquals("*/new#repo", hashDecoded.repoMatch)
        assertEquals(true, hashDecoded.triggerable)

        // 2. 4-space relative indent inside entry stays consistent when adding repo_match
        val indentFile = profilesDir.resolve("indent.yaml")
        Files.writeString(
            indentFile,
            "url: https://jenkins.example.com\nuser: jdoe\njobs:\n  svc:\n      path: Platform/Svc\n      triggerable: false\n",
        )
        ConfigLoader.upsertJobMapping(tempDir, "indent", "svc", "Platform/Svc2", repoMatch = "*/svc2")
        val indentDecoded = ConfigLoader.readProfileYaml(tempDir, "indent").jobs.getValue("svc")
        assertEquals("Platform/Svc2", indentDecoded.path)
        assertEquals("*/svc2", indentDecoded.repoMatch)

        // 3. Spaced empty `jobs: { }` and keyword alias `true`
        val spacedFile = profilesDir.resolve("spaced.yaml")
        Files.writeString(spacedFile, "url: https://jenkins.example.com\nuser: jdoe\njobs: { } # empty\n")
        ConfigLoader.upsertJobMapping(tempDir, "spaced", "true", "Platform/TrueSvc", repoMatch = null)
        val spacedDecoded = ConfigLoader.readProfileYaml(tempDir, "spaced")
        assertEquals("Platform/TrueSvc", spacedDecoded.jobs.getValue("true").path)
        assertEquals(false, spacedDecoded.jobs.getValue("true").triggerable)
    }
}

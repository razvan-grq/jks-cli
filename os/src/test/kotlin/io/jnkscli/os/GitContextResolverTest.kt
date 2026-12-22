package io.jnkscli.os

import io.jnkscli.core.model.ProcessResult
import io.jnkscli.core.model.ProcessRunner
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GitContextResolverTest {
    private class StubProcessRunner(
        private val responses: Map<List<String>, ProcessResult>,
    ) : ProcessRunner {
        override fun run(
            command: List<String>,
            workingDir: String?,
            timeoutMillis: Long,
        ): ProcessResult = responses[command] ?: ProcessResult(exitCode = 1, stdout = "", stderr = "stub miss: $command")
    }

    @Test
    fun `normalizes HTTPS SSH SCP and credential-bearing remote URLs consistently`() {
        assertEquals(
            "gitlab.example.com/platform/service-a",
            GitContextResolver.normalizeRemoteUrl("https://oauth2:secret@GitLab.Example.COM/platform/service-a.git"),
        )
        assertEquals(
            "gitlab.example.com/platform/service-a",
            GitContextResolver.normalizeRemoteUrl("git@GitLab.Example.COM:platform/service-a.git"),
        )
        assertEquals(
            "gitlab.example.com/platform/service-a",
            GitContextResolver.normalizeRemoteUrl("ssh://git@gitlab.example.com:2222/platform/service-a.git/"),
        )
        assertEquals(
            "github.com/org/nested/repo",
            GitContextResolver.normalizeRemoteUrl("git@github.com:org/nested/repo"),
        )
        // Windows drive path must not be mistaken for an SCP host
        assertEquals(
            "C:/repos/service-a",
            GitContextResolver.normalizeRemoteUrl("C:/repos/service-a.git"),
        )
    }

    @Test
    fun `returns null outside a git working tree`() {
        val resolver =
            GitContextResolver(
                StubProcessRunner(
                    mapOf(
                        listOf("git", "rev-parse", "--is-inside-work-tree") to ProcessResult(128, "", "not a git repo"),
                    ),
                ),
            )
        assertNull(resolver.resolve())
    }

    @Test
    fun `prefers origin, falls back to sole remote, and fails with exit 10 on multiple non-origin remotes`() {
        // Multiple remotes with `origin` -> picks `origin`
        val withOrigin =
            GitContextResolver(
                StubProcessRunner(
                    mapOf(
                        listOf("git", "rev-parse", "--is-inside-work-tree") to ProcessResult(0, "true\n", ""),
                        listOf("git", "remote") to ProcessResult(0, "upstream\norigin\n", ""),
                        listOf("git", "remote", "get-url", "origin") to ProcessResult(0, "git@gitlab.corp:team/svc.git\n", ""),
                        listOf("git", "branch", "--show-current") to ProcessResult(0, "feature/x\n", ""),
                        listOf("git", "rev-parse", "--abbrev-ref", "--symbolic-full-name", "@{u}") to
                            ProcessResult(0, "origin/develop\n", ""),
                        listOf("git", "config", "--get", "branch.feature/x.remote") to ProcessResult(0, "origin\n", ""),
                    ),
                ),
            )
        val ctx1 = assertNotNull(withOrigin.resolve())
        assertEquals("gitlab.corp/team/svc", ctx1.normalizedRemoteUrl)
        assertEquals("feature/x", ctx1.localBranch)
        assertEquals("develop", ctx1.upstreamBranch)
        assertFalse(ctx1.detachedHead)
        assertNotNull(ctx1.upstreamMismatchWarning)
        assertTrue(ctx1.upstreamMismatchWarning!!.contains("origin/develop"))

        // Sole non-origin remote -> picks it
        val soleRemote =
            GitContextResolver(
                StubProcessRunner(
                    mapOf(
                        listOf("git", "rev-parse", "--is-inside-work-tree") to ProcessResult(0, "true\n", ""),
                        listOf("git", "remote") to ProcessResult(0, "upstream\n", ""),
                        listOf("git", "remote", "get-url", "upstream") to ProcessResult(0, "https://github.com/org/repo.git\n", ""),
                        listOf("git", "branch", "--show-current") to ProcessResult(0, "main\n", ""),
                        listOf("git", "rev-parse", "--abbrev-ref", "--symbolic-full-name", "@{u}") to
                            ProcessResult(0, "upstream/main\n", ""),
                        listOf("git", "config", "--get", "branch.main.remote") to ProcessResult(0, "upstream\n", ""),
                    ),
                ),
            )
        val ctx2 = assertNotNull(soleRemote.resolve())
        assertEquals("github.com/org/repo", ctx2.normalizedRemoteUrl)
        assertEquals("main", ctx2.localBranch)
        assertEquals("main", ctx2.upstreamBranch)
        assertNull(ctx2.upstreamMismatchWarning)

        // Multiple remotes with no origin -> records ambiguousRemotes without failing eagerly
        val ambiguousRemotes =
            GitContextResolver(
                StubProcessRunner(
                    mapOf(
                        listOf("git", "rev-parse", "--is-inside-work-tree") to ProcessResult(0, "true\n", ""),
                        listOf("git", "remote") to ProcessResult(0, "fork\nupstream\n", ""),
                        listOf("git", "branch", "--show-current") to ProcessResult(0, "feature/x\n", ""),
                    ),
                ),
            )
        val ctx3 = assertNotNull(ambiguousRemotes.resolve())
        assertNull(ctx3.normalizedRemoteUrl)
        assertEquals(listOf("fork", "upstream"), ctx3.ambiguousRemotes)
        assertEquals("feature/x", ctx3.localBranch)
    }

    @Test
    fun `detects detached HEAD cleanly`() {
        val detached =
            GitContextResolver(
                StubProcessRunner(
                    mapOf(
                        listOf("git", "rev-parse", "--is-inside-work-tree") to ProcessResult(0, "true\n", ""),
                        listOf("git", "remote") to ProcessResult(0, "", ""),
                        listOf("git", "branch", "--show-current") to ProcessResult(0, "\n", ""),
                        listOf("git", "symbolic-ref", "--short", "HEAD") to ProcessResult(128, "", "not a symbolic ref"),
                    ),
                ),
            )
        val ctx = assertNotNull(detached.resolve())
        assertNull(ctx.localBranch)
        assertTrue(ctx.detachedHead)
    }

    @Test
    fun `resolves real git repository remote branch and detached HEAD`(
        @TempDir repoDir: Path,
    ) {
        val runner = JvmProcessRunner()
        fun git(vararg args: String) {
            val res = runner.run(listOf("git") + args, workingDir = repoDir.toString())
            assertEquals(0, res.exitCode, "git ${args.joinToString(" ")} failed: ${res.stderr}")
        }

        git("init", "-b", "feature/my-branch")
        git("config", "user.email", "dev@example.com")
        git("config", "user.name", "Dev")
        git("remote", "add", "origin", "git@gitlab.example.com:platform/service-a.git")
        Files.writeString(repoDir.resolve("README.md"), "hello\n")
        git("add", "README.md")
        git("commit", "-m", "init")

        val resolver = GitContextResolver(runner)
        val ctx = assertNotNull(resolver.resolve(repoDir))
        assertEquals("gitlab.example.com/platform/service-a", ctx.normalizedRemoteUrl)
        assertEquals("feature/my-branch", ctx.localBranch)
        assertFalse(ctx.detachedHead)

        // Detach HEAD and verify detection
        git("checkout", "--detach", "HEAD")
        val detachedCtx = assertNotNull(resolver.resolve(repoDir))
        assertNull(detachedCtx.localBranch)
        assertTrue(detachedCtx.detachedHead)
    }
}

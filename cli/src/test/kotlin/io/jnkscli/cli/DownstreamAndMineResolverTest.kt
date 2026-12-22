package io.jnkscli.cli

import io.jnkscli.core.config.ResolvedJobConfig
import io.jnkscli.core.config.ResolvedProfileConfig
import io.jnkscli.core.model.BuildCause
import io.jnkscli.core.model.CauseKind
import io.jnkscli.core.model.ChangeRequestInfo
import io.jnkscli.core.model.Origin
import io.jnkscli.core.model.RunStatus
import io.jnkscli.core.model.RunSummary
import io.jnkscli.core.model.Spec
import io.jnkscli.jenkins.JobChildSummary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class DownstreamAndMineResolverTest {
    private val profile =
        ResolvedProfileConfig(
            name = "work",
            url = "https://jenkins.example.com",
            origin = Origin.parse("https://jenkins.example.com"),
            user = "jdoe",
            jobs =
                mapOf(
                    "a" to ResolvedJobConfig(alias = "a", path = "Platform/A"),
                    "b" to ResolvedJobConfig(alias = "b", path = "Platform/B"),
                    "c" to ResolvedJobConfig(alias = "c", path = "Platform/C"),
                ),
        )

    private fun run(
        job: String,
        number: Int,
        child: String? = null,
        causes: List<BuildCause> = emptyList(),
    ): RunSummary {
        val childPart = if (child != null) ":$child" else ""
        return RunSummary(
            profile = "work",
            runId = "$job$childPart#$number",
            job = job,
            child = child,
            number = number,
            status = RunStatus.SUCCESS,
            causes = causes,
        )
    }

    private fun upstream(
        project: String,
        number: Int,
    ) = BuildCause(kind = CauseKind.UPSTREAM, upstreamProject = project, upstreamBuild = number)

    @Test
    @Spec("COMMANDS-01", "COMMANDS-02", "TRIGGER-04")
    fun `expands transitive chains, terminates on cycles, deduplicates causes, and excludes self-loops`() {
        val a = run("a", 1, causes = listOf(BuildCause(kind = CauseKind.USER, userId = "jdoe"), upstream("Platform/B", 2)))
        val b = run("b", 2, causes = listOf(upstream("Platform/A", 1), upstream("Platform/A", 1), upstream("Platform/B", 2)))
        val c = run("c", 3, causes = listOf(upstream("Platform/B", 2)))
        val unrelated = run("c", 9, causes = listOf(BuildCause(kind = CauseKind.USER, userId = "other")))
        val all = listOf(a, b, c, unrelated)

        val mine = DownstreamAndMineResolver.filterMine(all, profile)
        assertEquals(listOf("a#1", "b#2", "c#3"), mine.map(RunSummary::runId))

        val linked = DownstreamAndMineResolver.attachDownstreamRefs(all, profile).associateBy(RunSummary::runId)
        assertEquals(listOf("b#2"), linked.getValue("a#1").downstream.map { it.runId })
        assertEquals(listOf("a#1", "c#3"), linked.getValue("b#2").downstream.map { it.runId })
    }

    @Test
    @Spec("COMMANDS-02", "TRIGGER-04")
    fun `matches encoded multibranch upstream projects and change-request sourceBranch case-insensitively`() {
        val parent = run("a", 10, child = "feature/foo", causes = listOf(BuildCause(kind = CauseKind.USER, userId = "jdoe")))
        val child = run("b", 20, causes = listOf(upstream("Platform/A/feature%252Ffoo", 10)))
        val mine = DownstreamAndMineResolver.filterMine(listOf(parent, child), profile)
        assertEquals(listOf("a:feature/foo#10", "b#20"), mine.map(RunSummary::runId))

        val crChild =
            JobChildSummary(
                name = "PR-42",
                decodedName = "PR-42",
                displayName = "PR-42",
                title = "Fix bug",
                url = "https://jenkins.example.com/job/Platform/job/A/job/PR-42/",
                changeRequest = ChangeRequestInfo(id = "42", sourceBranch = "Feature/Foo", isFork = false),
            )
        val matched = DownstreamAndMineResolver.findChangeRequestForBranch(listOf(crChild), "feature/foo")
        assertNotNull(matched)
        assertEquals("PR-42", matched.decodedName)
    }
}

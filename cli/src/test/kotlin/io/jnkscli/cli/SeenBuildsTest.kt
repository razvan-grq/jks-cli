package io.jnkscli.cli

import io.jnkscli.core.model.RunStatus
import io.jnkscli.core.model.RunSummary
import io.jnkscli.core.model.Spec
import kotlin.test.Test
import kotlin.test.assertEquals

@Spec("COMMANDS-12")
class SeenBuildsTest {
    private fun build(
        number: Int,
        startedAt: Long,
        branch: String? = "develop",
    ) = RunSummary(
        profile = "work",
        runId = "service-a:$branch#$number",
        job = "service-a",
        child = branch,
        number = number,
        status = RunStatus.SUCCESS,
        timestampMillis = startedAt,
    )

    @Test
    fun `reports each build once, oldest first, per branch`() {
        val seen = SeenBuilds()
        assertEquals(listOf(4, 5), seen.takeNew(listOf(build(5, 50), build(4, 40))).map { it.number })
        assertEquals(emptyList(), seen.takeNew(listOf(build(5, 50), build(4, 40))))
        assertEquals(
            listOf("service-a:MR-1#1", "service-a:develop#6"),
            seen.takeNew(listOf(build(6, 70), build(5, 50), build(1, 60, branch = "MR-1"))).map { it.runId },
        )
    }

    @Test
    fun `deleting builds never makes an older one look new`() {
        val seen = SeenBuilds()
        seen.takeNew(listOf(build(5, 50), build(4, 40)))
        assertEquals(emptyList(), seen.takeNew(listOf(build(4, 40), build(3, 30))))
    }

    @Test
    fun `builds whose start times are out of order are still reported once`() {
        val seen = SeenBuilds()
        val builds = listOf(build(8, 100), build(7, 110))
        assertEquals(2, seen.takeNew(builds).size)
        assertEquals(emptyList(), seen.takeNew(builds))
    }

    @Test
    fun `a branch job that was created again starts over at build 1`() {
        val seen = SeenBuilds()
        seen.takeNew(listOf(build(9, 90)))
        assertEquals(listOf(1), seen.takeNew(listOf(build(1, 200))).map { it.number })
        assertEquals(listOf(2), seen.takeNew(listOf(build(2, 210), build(1, 200))).map { it.number })
    }
}

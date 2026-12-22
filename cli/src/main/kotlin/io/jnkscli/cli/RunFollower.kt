package io.jnkscli.cli

import io.jnkscli.core.config.ResolvedProfileConfig
import io.jnkscli.core.model.ExitCode
import io.jnkscli.core.model.RunSummary
import io.jnkscli.core.model.RuntimeJnksException
import io.jnkscli.core.model.Spec
import io.jnkscli.jenkins.JenkinsClient

/**
 * Keeps watching one job or branch across builds (`run watch --follow`, `COMMANDS-12`): builds already active
 * at the start plus every build that appears later. Builds that had finished before the start are not reported.
 *
 * Queue items are left out on purpose. A build is picked up once it has a number, so the hand-off from queue
 * item to build can never report the same build twice.
 */
@Spec("COMMANDS-12", "COMMANDS-07")
internal class RunFollower(
    private val client: JenkinsClient,
    private val profile: ResolvedProfileConfig,
    private val target: JobTarget,
    private val poller: RunPoller,
    private val onErr: (String) -> Unit,
    private val onResults: (List<WatchResultEntryJson>) -> Unit,
) {
    private val seen = SeenBuilds()
    private val exitCodes = mutableSetOf<ExitCode>()
    private var discoveryErrors = 0

    /** Runs until `--timeout`; returns [ExitCode.NOTHING_TO_WATCH] when no build was seen. */
    suspend fun follow(
        options: WatchPollOptions,
        onStarted: (activeBuilds: Int) -> Unit,
    ): ExitCode {
        val pending =
            seen.takeNew(fetchBuilds())
                .filter { it.status.isActive }
                .mapTo(mutableListOf()) { WatchedTarget.of(profile, it) }
        onStarted(pending.size)

        while (true) {
            report(poller.pollPass(pending, options))
            if (poller.isPastDeadline(options.deadlineMs)) break
            poller.sleepUntilNextPass(options)
            discoverNewBuilds(options.intervalMs).mapTo(pending) { WatchedTarget.of(profile, it) }
        }
        report(poller.buildTimeoutEntries(pending, options.streamHumanEntries))
        return if (exitCodes.isEmpty()) ExitCode.NOTHING_TO_WATCH else ExitCode.highestSeverity(exitCodes.toList())
    }

    private fun report(entries: List<WatchResultEntryJson>) {
        if (entries.isEmpty()) return
        entries.mapTo(exitCodes) { ExitCode.fromCode(it.exitCode) }
        onResults(entries)
    }

    // COMMANDS-07: an outage is tolerated for as long as it would be for a build being watched.
    private suspend fun discoverNewBuilds(intervalMs: Long): List<RunSummary> =
        try {
            val fresh = seen.takeNew(fetchBuilds())
            discoveryErrors = 0
            fresh
        } catch (e: RuntimeJnksException) {
            discoveryErrors += 1
            val maxRetries = outageRetries(intervalMs)
            if (discoveryErrors > maxRetries) throw e
            onErr(
                "Warning: could not look for new builds of ${TerminalSanitizer.sanitizeCell(target.label)} " +
                    "(retry $discoveryErrors/$maxRetries): ${TerminalSanitizer.sanitizeCell(e.message)}",
            )
            emptyList()
        }

    private suspend fun fetchBuilds(): List<RunSummary> =
        RunDiscovery.collectRunsForJob(client, profile, target.query(BUILDS_PER_BRANCH, includeQueue = false))

    private companion object {
        /** Builds of one branch that can start within a single interval without one being missed. */
        const val BUILDS_PER_BRANCH = 20
    }
}

/**
 * Remembers the newest build seen on each branch. Comparing with the newest build, rather than keeping a list,
 * means that deleting builds never makes an old one look new. The start time also counts, because numbering
 * starts again at 1 when a branch job is deleted and created again.
 */
internal class SeenBuilds {
    private data class Newest(
        val number: Int,
        val startedAt: Long,
    )

    private val newestByBranch = HashMap<String?, Newest>()

    /** Returns the builds not seen before, oldest first, and marks all of [builds] as seen. */
    fun takeNew(builds: List<RunSummary>): List<RunSummary> {
        val fresh = builds.filter(::isNew).sortedBy { it.timestampMillis ?: Long.MAX_VALUE }
        builds.forEach(::remember)
        return fresh
    }

    private fun isNew(build: RunSummary): Boolean {
        val number = build.number ?: return false
        val newest = newestByBranch[build.child] ?: return true
        return number > newest.number || (build.timestampMillis ?: 0L) > newest.startedAt
    }

    private fun remember(build: RunSummary) {
        val number = build.number ?: return
        val startedAt = build.timestampMillis ?: 0L
        val newest = newestByBranch[build.child] ?: Newest(number, startedAt)
        newestByBranch[build.child] = Newest(maxOf(number, newest.number), maxOf(startedAt, newest.startedAt))
    }
}

package io.jnkscli.cli

import io.jnkscli.core.config.ResolvedProfileConfig
import io.jnkscli.core.model.JnksException
import io.jnkscli.core.model.RunSummary
import io.jnkscli.core.model.Spec
import io.jnkscli.jenkins.JenkinsClient
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** The run whose downstream builds are wanted. A null [startedAtMillis] is looked up only when needed. */
internal data class DownstreamParent(
    val jobPath: String,
    val child: String?,
    val number: Int,
    val startedAtMillis: Long? = null,
)

/**
 * Finds runs triggered by one parent across the profile's configured jobs (`COMMANDS-06`, `COMMANDS-07`).
 *
 * A downstream build always starts after its parent, so a job is fully searched once a build at least as
 * old as the parent has been seen. Jobs whose first page does not reach that far back are searched deeper,
 * and a warning is emitted when even the deeper page does not. Unreadable jobs are skipped with a warning.
 */
@Spec("COMMANDS-06", "COMMANDS-07")
internal object DownstreamDiscovery {
    private const val FIRST_PAGE_BUILDS: Int = 10

    /** Jenkins caps the `builds` property at its newest 100 entries. */
    private const val DEEP_PAGE_BUILDS: Int = 100
    private const val MAX_CONCURRENT_DEEP_FETCHES: Int = 4

    suspend fun discover(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        parent: DownstreamParent,
        onWarning: (String) -> Unit,
    ): List<DiscoveredDownstream> {
        val firstPage =
            RunDiscovery.collectAllConfiguredRuns(
                client = client,
                profile = profile,
                buildsPerJob = FIRST_PAGE_BUILDS,
                includeQueue = false,
                onWarning = onWarning,
                jobErrorPolicy = JobErrorPolicy.WARN_AND_SKIP,
            )
        val deeper = searchDeeper(client, profile, parent, firstPage, onWarning)
        return DownstreamAndMineResolver.matchDownstreamCandidates(
            allRuns = (firstPage + deeper).distinctBy(RunSummary::runId),
            profile = profile,
            parentJobPath = parent.jobPath,
            parentChild = parent.child,
            parentNumber = parent.number,
        )
    }

    private suspend fun searchDeeper(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        parent: DownstreamParent,
        firstPage: List<RunSummary>,
        onWarning: (String) -> Unit,
    ): List<RunSummary> {
        val fullPages =
            firstPage.groupBy { JobBuildsKey(it.job, it.child) }.filterValues { it.size >= FIRST_PAGE_BUILDS }
        if (fullPages.isEmpty()) return emptyList()

        val startedAt = parent.startedAtMillis ?: fetchStartedAt(client, profile, parent)
        val unfinished = fullPages.filterValues { !it.reachesBackTo(startedAt) }.keys
        val semaphore = Semaphore(MAX_CONCURRENT_DEEP_FETCHES)
        val pages =
            coroutineScope {
                unfinished.map { key ->
                    async { semaphore.withPermit { fetchDeepPage(client, profile, key, startedAt) } }
                }.awaitAll()
            }
        pages.mapNotNull(DeepPage::warning).forEach(onWarning)
        return pages.flatMap(DeepPage::runs)
    }

    private suspend fun fetchStartedAt(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        parent: DownstreamParent,
    ): Long? =
        client.getRun(
            jenkinsJobPath = parent.jobPath,
            child = parent.child,
            buildNumber = parent.number,
            profileName = profile.name,
            jobDisplayName = profile.aliasForJobPath(parent.jobPath),
        ).summary.timestampMillis

    private suspend fun fetchDeepPage(
        client: JenkinsClient,
        profile: ResolvedProfileConfig,
        key: JobBuildsKey,
        startedAt: Long?,
    ): DeepPage {
        val label = TerminalSanitizer.sanitizeCell(key.child?.let { "${key.job}:$it" } ?: key.job)
        return try {
            val runs =
                client.listJobRuns(
                    jenkinsJobPath = profile.fullPathForJobRef(key.job),
                    child = key.child,
                    limit = DEEP_PAGE_BUILDS,
                    profileName = profile.name,
                    jobDisplayName = key.job,
                )
            val isComplete = runs.size < DEEP_PAGE_BUILDS || runs.reachesBackTo(startedAt)
            val warning =
                "Warning: only the latest $DEEP_PAGE_BUILDS builds of '$label' were searched for downstream runs; " +
                    "older ones may be missing."
            DeepPage(runs, warning.takeUnless { isComplete })
        } catch (e: JnksException) {
            if (!e.isIsolatedJobError()) throw e
            DeepPage(
                runs = emptyList(),
                warning =
                    "Warning: could not search older builds of '$label' for downstream runs; " +
                        "results may be incomplete: ${TerminalSanitizer.sanitizeCell(e.message)}",
            )
        }
    }

    private fun List<RunSummary>.reachesBackTo(startedAt: Long?): Boolean =
        startedAt != null && any { run -> run.timestampMillis?.let { it <= startedAt } == true }

    private data class JobBuildsKey(
        val job: String,
        val child: String?,
    )

    private data class DeepPage(
        val runs: List<RunSummary>,
        val warning: String?,
    )
}

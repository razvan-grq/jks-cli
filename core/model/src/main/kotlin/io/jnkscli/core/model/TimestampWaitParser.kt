package io.jnkscli.core.model

import kotlin.time.Instant

data class NodeWaitAnalysis(
    val hasTimestamps: Boolean,
    val totalWaitMillis: Long?,
    val unscopedWaitMillis: Long?,
    val stageWaitMillis: Map<String, Long?>,
) {
    companion object {
        val EMPTY =
            NodeWaitAnalysis(
                hasTimestamps = false,
                totalWaitMillis = null,
                unscopedWaitMillis = null,
                stageWaitMillis = emptyMap(),
            )
    }
}

/**
 * Parses Jenkins Pipeline console logs for executor/node wait durations (`COMMANDS-05`).
 *
 * Design verified against real Jenkins Pipeline logs:
 * 1. Measures strictly `[Pipeline] node` -> `Running on <agent> in <workspace>`, NOT
 *    `Still waiting to schedule task` (printed 15s late) or generic `Waiting for...`
 *    lines (which cause false positives on app logs like Spring).
 * 2. Accepts both bracketed (`[2026-12-16T06:21:47.434Z] ...`) and unbracketed
 *    (`2026-12-17T14:02:27.471Z  ...`) ISO-8601 Timestamper prefixes; degrades cleanly
 *    to `null` when logs lack timestamps.
 * 3. Tracks stage boundaries via `[Pipeline] { (<Stage Name>)` and `[Pipeline] }` /
 *    `[Pipeline] // parallel`. Sequential stages pair 1-to-1; inside `[Pipeline] parallel`
 *    when multiple branches or pending node allocations interleave, affected stages degrade
 *    cleanly to `null` rather than guessing wrong, while sequential stages before and after
 *    the parallel block remain exact.
 */
@Spec("COMMANDS-05")
object TimestampWaitParser {
    private sealed interface Scope {
        data class Stage(
            val name: String,
        ) : Scope

        data class Branch(
            val name: String,
        ) : Scope

        data object Parallel : Scope

        data object Block : Scope
    }

    private class PendingNode(
        val startInstant: Instant,
        val stageName: String?,
        var ambiguous: Boolean = false,
    )

    fun parse(consoleText: String): NodeWaitAnalysis = parseLines(consoleText.lineSequence())

    fun parseLines(lines: Sequence<String>): NodeWaitAnalysis {
        val state = WaitScanState()
        for (rawLine in lines) {
            state.processLine(rawLine)
        }
        return state.toAnalysis()
    }

    internal fun parseTimestampedLine(line: String): Pair<Instant, String>? =
        IsoTimestampScanner.parseTimestampedLine(line)

    private class WaitScanState {
        private var hasTimestamps = false
        private val scopes = ArrayDeque<Scope>()
        private var parallelDepth = 0
        private val parallelStagesSeen = LinkedHashSet<String>()
        private var parallelBranchCount = 0

        private var unpairedUntimestampedNode = false
        private val pendingNodes = ArrayDeque<PendingNode>()
        private val stageWaits = LinkedHashMap<String, Long>()
        private val ambiguousStages = LinkedHashSet<String>()
        private var unscopedWaitTotal: Long? = null
        private var unscopedAmbiguous = false
        private var totalWaitAccumulator = 0L
        private var anyWaitRecorded = false
        private var anyAmbiguousWait = false

        fun processLine(rawLine: String) {
            val cleanLine = rawLine.trimEnd('\r')
            val parsed = IsoTimestampScanner.parseTimestampedLine(cleanLine)
            val timestamp = parsed?.first
            val body = (parsed?.second ?: cleanLine).trim()
            if (timestamp != null) {
                hasTimestamps = true
            }
            PipelineLogLineParser.parse(body)?.let { applyEvent(it, timestamp) }
        }

        private fun applyEvent(
            event: PipelineEvent,
            timestamp: Instant?,
        ) {
            when (event) {
                PipelineEvent.ParallelStart -> enterParallel()
                PipelineEvent.ParallelEnd -> exitParallel()
                is PipelineEvent.StageOpen -> enterStage(event.name)
                is PipelineEvent.BranchOpen -> enterBranch(event.name)
                PipelineEvent.BlockOpen -> scopes.addLast(Scope.Block)
                PipelineEvent.BlockClose -> exitBlockScope()
                PipelineEvent.NodeRequested -> recordNodeRequest(timestamp)
                PipelineEvent.RunningOnAgent -> recordRunningOn(timestamp)
            }
        }

        private fun enterParallel() {
            scopes.addLast(Scope.Parallel)
            parallelDepth++
            if (parallelDepth == 1) {
                parallelStagesSeen.clear()
                parallelBranchCount = 0
            }
        }

        private fun exitParallel() {
            if (parallelDepth <= 0) return
            parallelDepth--
            while (scopes.isNotEmpty()) {
                if (scopes.removeLast() is Scope.Parallel) break
            }
            if (parallelDepth == 0) {
                parallelStagesSeen.clear()
                parallelBranchCount = 0
            }
        }

        private fun enterStage(stageName: String) {
            scopes.addLast(Scope.Stage(stageName))
            if (parallelDepth > 0) {
                parallelStagesSeen.add(stageName)
            }
        }

        private fun enterBranch(branchName: String) {
            scopes.addLast(Scope.Branch(branchName))
            if (parallelDepth > 0) {
                parallelBranchCount++
            }
        }

        private fun exitBlockScope() {
            if (scopes.isNotEmpty() && scopes.last() !is Scope.Parallel) {
                scopes.removeLast()
            }
        }

        private fun recordNodeRequest(timestamp: Instant?) {
            if (timestamp == null) {
                // An untimestamped `[Pipeline] node` cannot be paired safely; push an ambiguous sentinel
                // and taint active requests so no later `Running on` can ever steal a timestamped wait.
                unpairedUntimestampedNode = true
                anyAmbiguousWait = true
                val enclosingStage = scopes.asReversed().firstNotNullOfOrNull { (it as? Scope.Stage)?.name }
                val sentinel = PendingNode(startInstant = Instant.DISTANT_PAST, stageName = enclosingStage, ambiguous = true)
                pendingNodes.addLast(sentinel)
                markUnmarkedPendingAmbiguous(sentinel)
                return
            }
            val enclosingStage = scopes.asReversed().firstNotNullOfOrNull { (it as? Scope.Stage)?.name }
            val inMultiBranchParallel = parallelDepth > 0 && (parallelBranchCount > 1 || parallelStagesSeen.size > 1)
            val newNode =
                PendingNode(
                    startInstant = timestamp,
                    stageName = enclosingStage,
                    ambiguous = inMultiBranchParallel || unpairedUntimestampedNode,
                )
            pendingNodes.addLast(newNode)
            if (inMultiBranchParallel || unpairedUntimestampedNode || pendingNodes.size > 1) {
                markUnmarkedPendingAmbiguous(newNode)
            }
        }

        private fun markUnmarkedPendingAmbiguous(newNode: PendingNode) {
            anyAmbiguousWait = true
            // Only scan pending nodes that are not already marked ambiguous (keeps overlapping bursts O(1) amortized).
            for (p in pendingNodes.asReversed()) {
                if (p !== newNode && p.ambiguous) break
                p.ambiguous = true
                markScopeAmbiguous(p.stageName)
            }
            if (parallelDepth > 0) {
                ambiguousStages.addAll(parallelStagesSeen)
            }
        }

        private fun markScopeAmbiguous(stageName: String?) {
            if (stageName != null) {
                ambiguousStages.add(stageName)
            } else {
                unscopedAmbiguous = true
            }
        }

        private fun recordRunningOn(timestamp: Instant?) {
            if (pendingNodes.isEmpty()) return
            val pending = pendingNodes.removeFirst()
            if (timestamp == null || pending.ambiguous) {
                anyAmbiguousWait = true
                markScopeAmbiguous(pending.stageName)
                return
            }
            val waitMs = (timestamp - pending.startInstant).inWholeMilliseconds.coerceAtLeast(0L)
            anyWaitRecorded = true
            totalWaitAccumulator += waitMs
            addWaitToScope(pending.stageName, waitMs)
        }

        private fun addWaitToScope(
            stageName: String?,
            waitMs: Long,
        ) {
            when {
                stageName != null -> {
                    if (stageName !in ambiguousStages) {
                        stageWaits[stageName] = (stageWaits[stageName] ?: 0L) + waitMs
                    }
                }
                !unscopedAmbiguous -> {
                    unscopedWaitTotal = (unscopedWaitTotal ?: 0L) + waitMs
                }
            }
        }

        fun toAnalysis(): NodeWaitAnalysis {
            if (!hasTimestamps) return NodeWaitAnalysis.EMPTY
            // Any `[Pipeline] node` still pending at EOF cannot yield a completed wait duration.
            if (pendingNodes.isNotEmpty()) {
                anyAmbiguousWait = true
                pendingNodes.forEach { markScopeAmbiguous(it.stageName) }
            }
            return NodeWaitAnalysis(
                hasTimestamps = true,
                totalWaitMillis = resolveTotalWait(),
                unscopedWaitMillis = if (unscopedAmbiguous) null else unscopedWaitTotal,
                stageWaitMillis = buildFinalStageMap(),
            )
        }

        private fun resolveTotalWait(): Long? =
            when {
                anyAmbiguousWait -> null
                anyWaitRecorded -> totalWaitAccumulator
                else -> 0L
            }

        private fun buildFinalStageMap(): Map<String, Long?> =
            buildMap {
                for ((stage, wait) in stageWaits) {
                    put(stage, if (stage in ambiguousStages) null else wait)
                }
                for (stage in ambiguousStages) {
                    put(stage, null)
                }
            }
    }
}

package io.jkscli.core.model

import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.DateTimeParseException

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
    private val BRACKETED_LINE_REGEX =
        Regex("""^\[(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:?\d{2}))]\s?(.*)$""")

    private val UNBRACKETED_LINE_REGEX =
        Regex("""^(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:?\d{2}))\s+(.*)$""")

    private val STAGE_OPEN_REGEX = Regex("""^\[Pipeline]\s+\{\s+\((.+)\)$""")
    private val RUNNING_ON_REGEX = Regex("""^Running on .+ in .+$""")

    private val ISO_TIMESTAMP_FORMATTER: DateTimeFormatter =
        DateTimeFormatterBuilder()
            .append(DateTimeFormatter.ISO_LOCAL_DATE_TIME)
            .appendPattern("[XXX][XX][X]")
            .toFormatter()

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
        var hasTimestamps = false
        val scopes = ArrayDeque<Scope>()
        var parallelDepth = 0
        val parallelStagesSeen = LinkedHashSet<String>()
        var parallelBranchCount = 0

        val pendingNodes = ArrayDeque<PendingNode>()
        val stageWaits = LinkedHashMap<String, Long>()
        val ambiguousStages = LinkedHashSet<String>()
        var unscopedWaitTotal: Long? = null
        var unscopedAmbiguous = false
        var totalWaitAccumulator = 0L
        var anyWaitRecorded = false
        var anyAmbiguousWait = false

        for (rawLine in lines) {
            val cleanLine = rawLine.trimEnd('\r')
            val parsed = parseTimestampedLine(cleanLine)
            val timestamp = parsed?.first
            val body = (parsed?.second ?: cleanLine).trim()

            if (timestamp != null) {
                hasTimestamps = true
            }

            when {
                body == "[Pipeline] parallel" -> {
                    scopes.addLast(Scope.Parallel)
                    parallelDepth++
                    if (parallelDepth == 1) {
                        parallelStagesSeen.clear()
                        parallelBranchCount = 0
                    }
                }

                body == "[Pipeline] // parallel" -> {
                    if (parallelDepth > 0) {
                        parallelDepth--
                        while (scopes.isNotEmpty()) {
                            val popped = scopes.removeLast()
                            if (popped is Scope.Parallel) break
                        }
                        if (parallelDepth == 0) {
                            parallelStagesSeen.clear()
                            parallelBranchCount = 0
                        }
                    }
                }

                STAGE_OPEN_REGEX.matches(body) -> {
                    val label = STAGE_OPEN_REGEX.matchEntire(body)!!.groupValues[1].trim()
                    if (label.startsWith("Branch: ")) {
                        val branchName = label.removePrefix("Branch: ").trim()
                        scopes.addLast(Scope.Branch(branchName))
                        if (parallelDepth > 0) {
                            parallelBranchCount++
                        }
                    } else {
                        scopes.addLast(Scope.Stage(label))
                        if (parallelDepth > 0) {
                            parallelStagesSeen.add(label)
                        }
                    }
                }

                body == "[Pipeline] {" -> {
                    scopes.addLast(Scope.Block)
                }

                body == "[Pipeline] }" -> {
                    if (scopes.isNotEmpty() && scopes.last() !is Scope.Parallel) {
                        scopes.removeLast()
                    }
                }

                body == "[Pipeline] node" -> {
                    if (timestamp != null) {
                        val enclosingStage =
                            scopes.lastOrNull { it is Scope.Stage }?.let { (it as Scope.Stage).name }
                        val inMultiBranchParallel = parallelDepth > 0 && (parallelBranchCount > 1 || parallelStagesSeen.size > 1)
                        val pending =
                            PendingNode(
                                startInstant = timestamp,
                                stageName = enclosingStage,
                                ambiguous = inMultiBranchParallel,
                            )
                        pendingNodes.addLast(pending)

                        if (inMultiBranchParallel || pendingNodes.size > 1) {
                            anyAmbiguousWait = true
                            for (p in pendingNodes) {
                                p.ambiguous = true
                                if (p.stageName != null) {
                                    ambiguousStages.add(p.stageName)
                                } else {
                                    unscopedAmbiguous = true
                                }
                            }
                            if (parallelDepth > 0) {
                                ambiguousStages.addAll(parallelStagesSeen)
                            }
                        }
                    }
                }

                RUNNING_ON_REGEX.matches(body) -> {
                    if (pendingNodes.isNotEmpty()) {
                        val pending = pendingNodes.removeFirst()
                        if (timestamp == null || pending.ambiguous) {
                            anyAmbiguousWait = true
                            if (pending.stageName != null) {
                                ambiguousStages.add(pending.stageName)
                            } else {
                                unscopedAmbiguous = true
                            }
                        } else {
                            val waitMs = Duration.between(pending.startInstant, timestamp).toMillis().coerceAtLeast(0L)
                            anyWaitRecorded = true
                            totalWaitAccumulator += waitMs
                            if (pending.stageName != null) {
                                if (pending.stageName !in ambiguousStages) {
                                    stageWaits[pending.stageName] = (stageWaits[pending.stageName] ?: 0L) + waitMs
                                }
                            } else if (!unscopedAmbiguous) {
                                unscopedWaitTotal = (unscopedWaitTotal ?: 0L) + waitMs
                            }
                        }
                    }
                }
            }
        }

        if (!hasTimestamps) {
            return NodeWaitAnalysis.EMPTY
        }

        // Any `[Pipeline] node` still pending at EOF (e.g. active build waiting for an executor,
        // or aborted before `Running on ... in ...`) cannot yield a completed wait duration.
        if (pendingNodes.isNotEmpty()) {
            anyAmbiguousWait = true
            for (pending in pendingNodes) {
                if (pending.stageName != null) {
                    ambiguousStages.add(pending.stageName)
                } else {
                    unscopedAmbiguous = true
                }
            }
        }

        val finalStageMap = LinkedHashMap<String, Long?>()
        for ((stage, wait) in stageWaits) {
            finalStageMap[stage] = if (stage in ambiguousStages) null else wait
        }
        for (stage in ambiguousStages) {
            finalStageMap[stage] = null
        }

        val finalUnscoped = if (unscopedAmbiguous) null else unscopedWaitTotal
        val finalTotal =
            when {
                anyAmbiguousWait -> null
                anyWaitRecorded -> totalWaitAccumulator
                else -> 0L
            }

        return NodeWaitAnalysis(
            hasTimestamps = true,
            totalWaitMillis = finalTotal,
            unscopedWaitMillis = finalUnscoped,
            stageWaitMillis = finalStageMap,
        )
    }

    internal fun parseTimestampedLine(line: String): Pair<Instant, String>? {
        val match = BRACKETED_LINE_REGEX.matchEntire(line) ?: UNBRACKETED_LINE_REGEX.matchEntire(line) ?: return null
        val tsRaw = match.groupValues[1]
        val rest = match.groupValues[2]
        val instant =
            try {
                OffsetDateTime.parse(tsRaw, ISO_TIMESTAMP_FORMATTER).toInstant()
            } catch (_: DateTimeParseException) {
                return null
            }
        return instant to rest
    }
}

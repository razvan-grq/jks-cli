package io.jkscli.core.model

import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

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
    private const val PIPELINE_PREFIX = "[Pipeline]"
    private const val RUNNING_ON_PREFIX = "Running on "
    private const val IN_MARKER = " in "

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

    private class WaitScanState {
        private var hasTimestamps = false
        private val scopes = ArrayDeque<Scope>()
        private var parallelDepth = 0
        private val parallelStagesSeen = LinkedHashSet<String>()
        private var parallelBranchCount = 0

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
            val parsed = parseTimestampedLine(cleanLine)
            val timestamp = parsed?.first
            val body = (parsed?.second ?: cleanLine).trim()
            if (timestamp != null) {
                hasTimestamps = true
            }
            dispatchLine(body, timestamp)
        }

        private fun dispatchLine(
            body: String,
            timestamp: Instant?,
        ) {
            val stageLabel = parseStageOpenLabel(body)
            when {
                body == "[Pipeline] parallel" -> enterParallel()
                body == "[Pipeline] // parallel" -> exitParallel()
                stageLabel != null -> enterStageOrBranch(stageLabel)
                body == "[Pipeline] {" -> scopes.addLast(Scope.Block)
                body == "[Pipeline] }" -> exitBlockScope()
                body == "[Pipeline] node" -> recordNodeRequest(timestamp)
                isRunningOnLine(body) -> recordRunningOn(timestamp)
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

        private fun enterStageOrBranch(stageLabel: String) {
            if (stageLabel.startsWith("Branch: ")) {
                scopes.addLast(Scope.Branch(stageLabel.removePrefix("Branch: ").trim()))
                if (parallelDepth > 0) parallelBranchCount++
            } else {
                scopes.addLast(Scope.Stage(stageLabel))
                if (parallelDepth > 0) parallelStagesSeen.add(stageLabel)
            }
        }

        private fun exitBlockScope() {
            if (scopes.isNotEmpty() && scopes.last() !is Scope.Parallel) {
                scopes.removeLast()
            }
        }

        private fun recordNodeRequest(timestamp: Instant?) {
            if (timestamp == null) return
            val enclosingStage = scopes.lastOrNull { it is Scope.Stage }?.let { (it as Scope.Stage).name }
            val inMultiBranchParallel = parallelDepth > 0 && (parallelBranchCount > 1 || parallelStagesSeen.size > 1)
            pendingNodes.addLast(
                PendingNode(
                    startInstant = timestamp,
                    stageName = enclosingStage,
                    ambiguous = inMultiBranchParallel,
                ),
            )
            if (inMultiBranchParallel || pendingNodes.size > 1) {
                markAllPendingAmbiguous()
            }
        }

        private fun markAllPendingAmbiguous() {
            anyAmbiguousWait = true
            for (p in pendingNodes) {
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
            val waitMs = Duration.between(pending.startInstant, timestamp).toMillis().coerceAtLeast(0L)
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
            val finalStageMap =
                buildMap<String, Long?> {
                    for ((stage, wait) in stageWaits) {
                        put(stage, if (stage in ambiguousStages) null else wait)
                    }
                    for (stage in ambiguousStages) {
                        put(stage, null)
                    }
                }
            val finalTotal =
                when {
                    anyAmbiguousWait -> null
                    anyWaitRecorded -> totalWaitAccumulator
                    else -> 0L
                }
            return NodeWaitAnalysis(
                hasTimestamps = true,
                totalWaitMillis = finalTotal,
                unscopedWaitMillis = if (unscopedAmbiguous) null else unscopedWaitTotal,
                stageWaitMillis = finalStageMap,
            )
        }
    }

    internal fun parseTimestampedLine(line: String): Pair<Instant, String>? {
        val bracketed = line.isNotEmpty() && line[0] == '['
        val tsStart = if (bracketed) 1 else 0
        val parsedTs = parseIsoInstantAt(line, tsStart) ?: return null
        val instant = parsedTs.first
        var pos = parsedTs.second

        if (bracketed) {
            if (pos >= line.length || line[pos] != ']') return null
            pos++
            if (pos < line.length && line[pos].isWhitespace()) pos++
            return instant to line.substring(pos)
        }
        val wsStart = pos
        while (pos < line.length && line[pos].isWhitespace()) pos++
        if (pos == wsStart) return null
        return instant to line.substring(pos)
    }

    private fun parseStageOpenLabel(body: String): String? {
        if (!body.startsWith(PIPELINE_PREFIX) || !body.endsWith(')')) return null
        var i = PIPELINE_PREFIX.length
        val afterPrefix = i
        while (i < body.length && body[i].isWhitespace()) i++
        if (i == afterPrefix || i >= body.length || body[i] != '{') return null
        i++
        val afterBrace = i
        while (i < body.length && body[i].isWhitespace()) i++
        if (i == afterBrace || i >= body.length || body[i] != '(') return null
        val labelStart = i + 1
        val labelEnd = body.length - 1
        if (labelStart >= labelEnd) return null
        return body.substring(labelStart, labelEnd).trim()
    }

    private fun isRunningOnLine(body: String): Boolean {
        if (!body.startsWith(RUNNING_ON_PREFIX)) return false
        val inIdx = body.indexOf(IN_MARKER, startIndex = RUNNING_ON_PREFIX.length + 1)
        return inIdx != -1 && inIdx + IN_MARKER.length < body.length
    }

    /**
     * Parses `YYYY-MM-DDTHH:MM:SS(.frac)?(Z|[+-]HH:?MM)` starting at [start] without regex or
     * `DateTimeFormatter`, returning `(Instant, nextIndex)` or `null` on mismatch/invalid date.
     */
    private fun parseIsoInstantAt(
        s: String,
        start: Int,
    ): Pair<Instant, Int>? {
        if (!hasIsoDateTimeSeparators(s, start)) return null
        val year = parseDigits(s, start, 4)
        val month = parseDigits(s, start + 5, 2)
        val day = parseDigits(s, start + 8, 2)
        val hour = parseDigits(s, start + 11, 2)
        val minute = parseDigits(s, start + 14, 2)
        val second = parseDigits(s, start + 17, 2)
        if ((year or month or day or hour or minute or second) < 0) return null

        val frac = parseFractionalNanos(s, start + 19) ?: return null
        val offset = parseZoneOffsetSeconds(s, frac.second) ?: return null

        val instant =
            try {
                LocalDate.of(year, month, day)
                    .atTime(hour, minute, second, frac.first)
                    .toInstant(ZoneOffset.ofTotalSeconds(offset.first))
            } catch (_: DateTimeException) {
                return null
            }
        return instant to offset.second
    }

    private fun hasIsoDateTimeSeparators(
        s: String,
        start: Int,
    ): Boolean {
        // Minimum length: `YYYY-MM-DDTHH:MM:SSZ` = 20 chars
        if (start + 20 > s.length) return false
        val dateSepsOk = s[start + 4] == '-' && s[start + 7] == '-' && s[start + 10] == 'T'
        val timeSepsOk = s[start + 13] == ':' && s[start + 16] == ':'
        return dateSepsOk && timeSepsOk
    }

    private fun parseFractionalNanos(
        s: String,
        pos: Int,
    ): Pair<Int, Int>? {
        if (pos >= s.length || s[pos] != '.') return 0 to pos
        var i = pos + 1
        val digitStart = i
        var nanos = 0
        var scale = 100_000_000
        while (i < s.length && s[i] in '0'..'9') {
            if (scale > 0) {
                nanos += (s[i] - '0') * scale
                scale /= 10
            }
            i++
        }
        return if (i == digitStart) null else nanos to i
    }

    private fun parseZoneOffsetSeconds(
        s: String,
        pos: Int,
    ): Pair<Int, Int>? {
        if (pos >= s.length) return null
        return when (val ch = s[pos]) {
            'Z' -> 0 to (pos + 1)
            '+', '-' -> parseNumericOffset(s, pos + 1, sign = if (ch == '+') 1 else -1)
            else -> null
        }
    }

    private fun parseNumericOffset(
        s: String,
        pos: Int,
        sign: Int,
    ): Pair<Int, Int>? {
        val hours = parseDigits(s, pos, 2)
        if (hours < 0 || hours > 18) return null
        var next = pos + 2
        if (next < s.length && s[next] == ':') next++
        val minutes = parseDigits(s, next, 2)
        if (minutes < 0 || minutes > 59) return null
        val totalSeconds = sign * (hours * 3600 + minutes * 60)
        if (totalSeconds < -64800 || totalSeconds > 64800) return null
        return totalSeconds to (next + 2)
    }

    private fun parseDigits(
        s: String,
        start: Int,
        count: Int,
    ): Int {
        if (start + count > s.length) return -1
        var value = 0
        for (i in start until start + count) {
            val d = s[i] - '0'
            if (d < 0 || d > 9) return -1
            value = value * 10 + d
        }
        return value
    }
}

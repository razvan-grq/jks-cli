package io.jnkscli.core.model

/**
 * Typed domain events extracted from Jenkins Pipeline console log lines (`COMMANDS-05`).
 */
@Spec("COMMANDS-05")
internal sealed interface PipelineEvent {
    data object ParallelStart : PipelineEvent

    data object ParallelEnd : PipelineEvent

    data class StageOpen(
        val name: String,
    ) : PipelineEvent

    data class BranchOpen(
        val name: String,
    ) : PipelineEvent

    data object BlockOpen : PipelineEvent

    data object BlockClose : PipelineEvent

    data object NodeRequested : PipelineEvent

    data object RunningOnAgent : PipelineEvent
}

/**
 * Classifies stripped Jenkins Pipeline console log bodies into [PipelineEvent] values (`COMMANDS-05`).
 */
@Spec("COMMANDS-05")
internal object PipelineLogLineParser {
    private const val PIPELINE_PREFIX = "[Pipeline]"
    private const val BRANCH_LABEL_PREFIX = "Branch: "
    private const val RUNNING_ON_PREFIX = "Running on "
    private const val IN_MARKER = " in "

    fun parse(body: String): PipelineEvent? =
        when (body) {
            "[Pipeline] parallel" -> PipelineEvent.ParallelStart
            "[Pipeline] // parallel" -> PipelineEvent.ParallelEnd
            "[Pipeline] {" -> PipelineEvent.BlockOpen
            "[Pipeline] }" -> PipelineEvent.BlockClose
            "[Pipeline] node" -> PipelineEvent.NodeRequested
            else -> parseStructuredEvent(body)
        }

    private fun parseStructuredEvent(body: String): PipelineEvent? {
        val label = parseStageOpenLabel(body)
        if (label != null) {
            return if (label.startsWith(BRANCH_LABEL_PREFIX)) {
                PipelineEvent.BranchOpen(label.removePrefix(BRANCH_LABEL_PREFIX).trim())
            } else {
                PipelineEvent.StageOpen(label)
            }
        }
        return if (isRunningOnLine(body)) PipelineEvent.RunningOnAgent else null
    }

    private fun parseStageOpenLabel(body: String): String? {
        if (!body.startsWith(PIPELINE_PREFIX) || !body.endsWith(')')) return null
        val afterBrace = expectWhitespaceThenChar(body, PIPELINE_PREFIX.length, '{') ?: return null
        val afterParen = expectWhitespaceThenChar(body, afterBrace, '(') ?: return null
        val labelEnd = body.length - 1
        return if (afterParen < labelEnd) body.substring(afterParen, labelEnd).trim() else null
    }

    private fun expectWhitespaceThenChar(
        s: String,
        from: Int,
        expected: Char,
    ): Int? {
        var i = from
        while (i < s.length && s[i].isWhitespace()) i++
        if (i == from || i >= s.length || s[i] != expected) return null
        return i + 1
    }

    private fun isRunningOnLine(body: String): Boolean {
        if (!body.startsWith(RUNNING_ON_PREFIX)) return false
        val inIdx = body.indexOf(IN_MARKER, startIndex = RUNNING_ON_PREFIX.length + 1)
        return inIdx != -1 && inIdx + IN_MARKER.length < body.length
    }
}

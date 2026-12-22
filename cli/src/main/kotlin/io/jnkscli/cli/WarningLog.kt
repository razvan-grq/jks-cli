package io.jnkscli.cli

import io.jnkscli.core.model.Spec

/**
 * Emits warnings that a result may be incomplete immediately (stderr) and keeps them for the `warnings`
 * field of the `--json` payload, so callers reading only stdout never mistake a partial result for a full one.
 */
@Spec("CLI-02", "COMMANDS-07")
internal class WarningLog(
    private val sink: (String) -> Unit,
) {
    private val recorded = mutableListOf<String>()

    val messages: List<String>
        get() = recorded.toList()

    fun warn(message: String) {
        record(message)
        sink(message)
    }

    /** Keeps [message] for JSON only, for warnings that `--quiet` hides from stderr. */
    fun record(message: String) {
        recorded += message
    }
}

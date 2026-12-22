package io.jnkscli.core.model

/**
 * Watch notification filter mode selected via `--notify`, `--notify=all`, or `--notify=failure` (`CLI-08`).
 */
@Spec("CLI-08", "COMMANDS-10")
enum class NotifyMode(
    val wireName: String,
) {
    ALL("all"),
    FAILURE("failure"),
    ;

    fun includes(outcome: NotificationOutcome): Boolean =
        when (this) {
            ALL -> true
            FAILURE -> outcome.matchesFailureOnly
        }

    companion object {
        /**
         * Parses an attached lowercase `--notify=<mode>` value strictly (rejecting empty, uppercase,
         * or unknown values with [UsageException] / exit `10`).
         */
        fun parse(raw: String): NotifyMode =
            when (raw) {
                ALL.wireName -> ALL
                FAILURE.wireName -> FAILURE
                else ->
                    throw UsageException(
                        "Invalid --notify value '$raw': expected 'all' or 'failure' (lowercase, attached with '=')",
                    )
            }
    }
}

/**
 * Eligible terminal watch outcomes in the exact summary display order defined by `COMMANDS-10`.
 */
@Spec("COMMANDS-10", "CLI-09")
enum class NotificationOutcome(
    val displayLabel: String,
    val groupLabel: String,
    val matchesFailureOnly: Boolean,
) {
    FAILURE(displayLabel = "failed", groupLabel = "failed", matchesFailureOnly = true),
    UNSTABLE(displayLabel = "unstable", groupLabel = "unstable", matchesFailureOnly = true),
    SUCCESS(displayLabel = "passed", groupLabel = "succeeded", matchesFailureOnly = false),
    ABORTED(displayLabel = "aborted", groupLabel = "aborted", matchesFailureOnly = false),
    NOT_BUILT(displayLabel = "not built", groupLabel = "not built", matchesFailureOnly = false),
    QUEUE_CANCELLED(displayLabel = "cancelled", groupLabel = "cancelled", matchesFailureOnly = false),
    ;

    companion object {
        fun fromTerminalRunStatus(status: RunStatus): NotificationOutcome? =
            when (status) {
                RunStatus.FAILURE -> FAILURE
                RunStatus.UNSTABLE -> UNSTABLE
                RunStatus.SUCCESS -> SUCCESS
                RunStatus.ABORTED -> ABORTED
                RunStatus.NOT_BUILT -> NOT_BUILT
                RunStatus.QUEUED, RunStatus.RUNNING -> null
            }
    }
}

/**
 * Invocation-scoped deduplication identity for a watched terminal event (`COMMANDS-10`, `NAMING-02`).
 * Normalizes [jenkinsJobPath] (slash-collapsed, lowercase) while keeping [child] case-sensitive.
 * Never passed to desktop notification adapters (`CLI-09`).
 */
@Spec("COMMANDS-10", "NAMING-02")
data class WatchEventKey(
    val profileName: String,
    val jenkinsJobPath: String,
    val child: String?,
    val ref: RunRef,
) {
    val normalizedJobPath: String = JenkinsJobPath.of(jenkinsJobPath).value.lowercase()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WatchEventKey) return false
        return profileName == other.profileName &&
            normalizedJobPath == other.normalizedJobPath &&
            child == other.child &&
            ref == other.ref
    }

    override fun hashCode(): Int {
        var result = profileName.hashCode()
        result = 31 * result + normalizedJobPath.hashCode()
        result = 31 * result + (child?.hashCode() ?: 0)
        result = 31 * result + ref.hashCode()
        return result
    }
}

/**
 * Typed completion event derived from a resolved watch target before flattening into JSON (`COMMANDS-10`, `CLI-09`).
 */
@Spec("COMMANDS-10", "CLI-09")
data class WatchCompletionEvent(
    val key: WatchEventKey,
    val configuredJobAlias: String?,
    val ref: RunRef,
    val outcome: NotificationOutcome,
    val durationMillis: Long? = null,
)

/**
 * Privacy-bounded notification payload handed to an OS [DesktopNotifier] adapter (`CLI-09`).
 */
@Spec("CLI-09")
data class DesktopNotification(
    val title: String,
    val body: String,
) {
    init {
        require(title.isNotEmpty()) { "Notification title cannot be empty" }
        require(body.isNotEmpty()) { "Notification body cannot be empty" }
    }
}

/**
 * Outcome of a single non-retried desktop notification delivery attempt (`CLI-09`, `RELEASE-05`).
 * Error reasons stay strictly internal and are never echoed to users.
 */
@Spec("CLI-09", "RELEASE-05")
sealed interface NotificationDeliveryResult {
    data object Delivered : NotificationDeliveryResult

    data object Unavailable : NotificationDeliveryResult

    data class Failed(
        val reason: String,
    ) : NotificationDeliveryResult
}

/**
 * Platform delivery port for opt-in foreground watch notifications (`CLI-09`, `RELEASE-05`).
 */
@Spec("CLI-09", "RELEASE-05")
interface DesktopNotifier {
    fun send(
        notification: DesktopNotification,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    ): NotificationDeliveryResult

    companion object {
        const val DEFAULT_TIMEOUT_MILLIS: Long = 2_000L
    }
}

/**
 * Pure per-invocation selector that deduplicates terminal watch events and filters them per [NotifyMode]
 * before grouping (`COMMANDS-10`).
 */
@Spec("COMMANDS-10")
class WatchNotificationSelector(
    private val mode: NotifyMode,
) {
    private val seenKeys = HashSet<WatchEventKey>()

    fun selectPassBatch(passEvents: List<WatchCompletionEvent>): List<WatchCompletionEvent> =
        buildList {
            for (event in passEvents) {
                if (!seenKeys.add(event.key)) continue
                if (mode.includes(event.outcome)) {
                    add(event)
                }
            }
        }
}

/**
 * Renders privacy-bounded desktop notifications from already-selected `COMMANDS-10` batches (`CLI-09`).
 * Single events show only locally configured job alias (fallback `Build`), build/queue ref, outcome, and optional
 * duration. Grouped summaries show only total count and non-zero outcome counts in `COMMANDS-10` order.
 */
@Spec("CLI-09", "COMMANDS-10")
object NotificationMessageFormatter {
    const val FIXED_TITLE: String = "Jenkins CLI"
    const val FALLBACK_JOB_LABEL: String = "Build"
    const val MAX_ALIAS_CODE_POINTS: Int = 64
    const val MAX_BODY_CODE_POINTS: Int = 240
    private const val SEPARATOR: String = " \u00B7 "

    fun formatBatch(
        events: List<WatchCompletionEvent>,
        sanitizeText: (String) -> String,
        formatDuration: (Long) -> String,
    ): DesktopNotification? {
        if (events.isEmpty()) return null
        val rawBody =
            if (events.size == 1) {
                formatSingle(events.single(), sanitizeText, formatDuration)
            } else {
                formatGroup(events)
            }
        return DesktopNotification(
            title = FIXED_TITLE,
            body = boundCodePoints(rawBody, MAX_BODY_CODE_POINTS),
        )
    }

    private fun formatSingle(
        event: WatchCompletionEvent,
        sanitizeText: (String) -> String,
        formatDuration: (Long) -> String,
    ): String {
        val alias =
            event.configuredJobAlias
                ?.let(sanitizeText)
                ?.trim()
                ?.takeIf(String::isNotEmpty)
                ?.let { boundCodePoints(it, MAX_ALIAS_CODE_POINTS) }
        val subject = if (event.outcome == NotificationOutcome.QUEUE_CANCELLED) "Queue" else FALLBACK_JOB_LABEL
        val projectClause = if (alias != null) " on project $alias" else ""
        val durationSuffix =
            if (event.outcome != NotificationOutcome.QUEUE_CANCELLED) {
                event.durationMillis
                    ?.takeIf { it >= 0L }
                    ?.let(formatDuration)
                    ?.takeIf(String::isNotBlank)
                    ?.let { " (${sanitizeText(it)})" }
                    .orEmpty()
            } else {
                ""
            }
        return "$subject ${event.ref.format()}$projectClause ${event.outcome.displayLabel}$durationSuffix"
    }

    private fun formatGroup(events: List<WatchCompletionEvent>): String {
        val counts = events.groupingBy(WatchCompletionEvent::outcome).eachCount()
        val breakdown =
            NotificationOutcome.entries.mapNotNull { outcome ->
                val count = counts[outcome] ?: 0
                if (count > 0) "$count ${outcome.groupLabel}" else null
            }
        return (listOf("${events.size} builds") + breakdown).joinToString(SEPARATOR)
    }

    private fun boundCodePoints(
        text: String,
        maxCodePoints: Int,
    ): String {
        if (maxCodePoints <= 0) return ""
        val total = text.codePointCount(0, text.length)
        if (total <= maxCodePoints) return text
        if (maxCodePoints == 1) return "\u2026"
        val endIndex = text.offsetByCodePoints(0, maxCodePoints - 1)
        return text.substring(0, endIndex) + "\u2026"
    }
}

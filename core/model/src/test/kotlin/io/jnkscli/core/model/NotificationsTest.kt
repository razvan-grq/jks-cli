package io.jnkscli.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NotificationsTest {
    @Test
    @Spec("CLI-08")
    fun `NotifyMode parse accepts only lowercase all and failure`() {
        assertEquals(NotifyMode.ALL, NotifyMode.parse("all"))
        assertEquals(NotifyMode.FAILURE, NotifyMode.parse("failure"))

        for (invalid in listOf("", " ", "ALL", "Failure", "success", "all ", " all", "none")) {
            assertFailsWith<UsageException>("Expected UsageException for '$invalid'") {
                NotifyMode.parse(invalid)
            }
        }
    }

    @Test
    @Spec("COMMANDS-10")
    fun `selector implements full outcome eligibility matrix and filters before grouping`() {
        val outcomes =
            listOf(
                NotificationOutcome.FAILURE,
                NotificationOutcome.UNSTABLE,
                NotificationOutcome.SUCCESS,
                NotificationOutcome.ABORTED,
                NotificationOutcome.NOT_BUILT,
                NotificationOutcome.QUEUE_CANCELLED,
            )
        val events =
            outcomes.mapIndexed { idx, outcome ->
                WatchCompletionEvent(
                    key = WatchEventKey("work", "Platform/Svc", null, RunRef.BuildNumber(idx + 1)),
                    configuredJobAlias = "svc",
                    ref = RunRef.BuildNumber(idx + 1),
                    outcome = outcome,
                    durationMillis = 10_000L,
                )
            }

        val allSelected = WatchNotificationSelector(NotifyMode.ALL).selectPassBatch(events)
        assertEquals(outcomes, allSelected.map(WatchCompletionEvent::outcome))

        val failureSelected = WatchNotificationSelector(NotifyMode.FAILURE).selectPassBatch(events)
        assertEquals(
            listOf(NotificationOutcome.FAILURE, NotificationOutcome.UNSTABLE),
            failureSelected.map(WatchCompletionEvent::outcome),
        )
    }

    @Test
    @Spec("COMMANDS-10")
    fun `selector deduplicates by full event key while keeping distinct branches jobs and profiles separate`() {
        val selector = WatchNotificationSelector(NotifyMode.ALL)
        val main42 =
            WatchCompletionEvent(
                key = WatchEventKey("work", "Platform/Svc", "main", RunRef.BuildNumber(42)),
                configuredJobAlias = "svc",
                ref = RunRef.BuildNumber(42),
                outcome = NotificationOutcome.FAILURE,
            )
        val feat42 =
            WatchCompletionEvent(
                key = WatchEventKey("work", "Platform/Svc", "feature/x", RunRef.BuildNumber(42)),
                configuredJobAlias = "svc",
                ref = RunRef.BuildNumber(42),
                outcome = NotificationOutcome.FAILURE,
            )
        val otherProfile42 =
            WatchCompletionEvent(
                key = WatchEventKey("staging", "Platform/Svc", "main", RunRef.BuildNumber(42)),
                configuredJobAlias = "svc",
                ref = RunRef.BuildNumber(42),
                outcome = NotificationOutcome.FAILURE,
            )
        val otherJob42 =
            WatchCompletionEvent(
                key = WatchEventKey("work", "Platform/Other", "main", RunRef.BuildNumber(42)),
                configuredJobAlias = "svc",
                ref = RunRef.BuildNumber(42),
                outcome = NotificationOutcome.FAILURE,
            )

        val pass1 = selector.selectPassBatch(listOf(main42, main42.copy(), feat42, otherProfile42, otherJob42))
        assertEquals(4, pass1.size)

        // Repeat across passes is suppressed, including normalized case/slash job path aliases (NAMING-02).
        val pass2 =
            selector.selectPassBatch(
                listOf(
                    main42,
                    feat42,
                    main42.copy(key = WatchEventKey("work", "platform//svc/", "main", RunRef.BuildNumber(42))),
                ),
            )
        assertTrue(pass2.isEmpty())

        // Child names remain case-sensitive; QueueId(42) vs BuildNumber(42) and child=null vs "main" stay distinct.
        val upperMain42 = main42.copy(key = WatchEventKey("work", "Platform/Svc", "MAIN", RunRef.BuildNumber(42)))
        val nullChild42 = main42.copy(key = WatchEventKey("work", "Platform/Svc", null, RunRef.BuildNumber(42)))
        val queue42 = main42.copy(key = WatchEventKey("work", "Platform/Svc", "main", RunRef.QueueId(42L)), ref = RunRef.QueueId(42L))
        val pass3 = selector.selectPassBatch(listOf(upperMain42, nullChild42, queue42))
        assertEquals(3, pass3.size)
    }

    @Test
    @Spec("COMMANDS-10", "CLI-09")
    fun `formatter renders single and grouped notifications cleanly with privacy bounds`() {
        assertNull(
            NotificationMessageFormatter.formatBatch(emptyList(), { it }, { "${it}ms" }),
        )
        assertFailsWith<IllegalArgumentException> { DesktopNotification("", "body") }
        assertFailsWith<IllegalArgumentException> { DesktopNotification("Jenkins CLI", "") }

        val single =
            WatchCompletionEvent(
                key = WatchEventKey("work", "Platform/Service-A", "feature/secret", RunRef.BuildNumber(42)),
                configuredJobAlias = "service-a",
                ref = RunRef.BuildNumber(42),
                outcome = NotificationOutcome.SUCCESS,
                durationMillis = 134_000L,
            )
        val renderedSingle =
            NotificationMessageFormatter.formatBatch(
                events = listOf(single),
                sanitizeText = { it },
                formatDuration = { "2m 14s" },
            )
        assertEquals(DesktopNotification("Jenkins CLI", "Build #42 on project service-a passed (2m 14s)"), renderedSingle)

        // 0ms duration included; blank formatted duration omitted.
        assertEquals(
            DesktopNotification("Jenkins CLI", "Build #42 on project service-a passed (0ms)"),
            NotificationMessageFormatter.formatBatch(listOf(single.copy(durationMillis = 0L)), { it }, { "0ms" }),
        )
        assertEquals(
            DesktopNotification("Jenkins CLI", "Build #42 on project service-a passed"),
            NotificationMessageFormatter.formatBatch(listOf(single.copy(durationMillis = 5_000L)), { it }, { "   " }),
        )

        // Unmapped job omits `on project ...`, negative/null duration omitted.
        val unmapped =
            WatchCompletionEvent(
                key = WatchEventKey("work", "Secret/Folder/Job", "secret-branch", RunRef.BuildNumber(7)),
                configuredJobAlias = null,
                ref = RunRef.BuildNumber(7),
                outcome = NotificationOutcome.FAILURE,
                durationMillis = -5L,
            )
        assertEquals(
            DesktopNotification("Jenkins CLI", "Build #7 failed"),
            NotificationMessageFormatter.formatBatch(listOf(unmapped), { it }, { "bad" }),
        )

        // Control-only alias omits `on project ...`.
        val blankAlias = single.copy(configuredJobAlias = "   ", durationMillis = null)
        assertEquals(
            DesktopNotification("Jenkins CLI", "Build #42 passed"),
            NotificationMessageFormatter.formatBatch(listOf(blankAlias), { "" }, { "0ms" }),
        )

        // Queue cancellation never shows duration.
        val cancelledQueue =
            WatchCompletionEvent(
                key = WatchEventKey("work", "Platform/Service-A", null, RunRef.QueueId(7L)),
                configuredJobAlias = "service-a",
                ref = RunRef.QueueId(7L),
                outcome = NotificationOutcome.QUEUE_CANCELLED,
                durationMillis = 12_000L,
            )
        assertEquals(
            DesktopNotification("Jenkins CLI", "Queue #q7 on project service-a cancelled"),
            NotificationMessageFormatter.formatBatch(listOf(cancelledQueue), { it }, { "12s" }),
        )

        // Exact alias boundary: 64 code points kept verbatim; 65 truncated to 63 + ellipsis.
        val exact64 = "a".repeat(NotificationMessageFormatter.MAX_ALIAS_CODE_POINTS)
        assertEquals(
            DesktopNotification("Jenkins CLI", "Build #42 on project $exact64 passed"),
            NotificationMessageFormatter.formatBatch(listOf(single.copy(configuredJobAlias = exact64, durationMillis = null)), { it }, { "" }),
        )
        val over65 = "🚀".repeat(65)
        val truncatedAliasBody =
            NotificationMessageFormatter.formatBatch(listOf(single.copy(configuredJobAlias = over65, durationMillis = null)), { it }, { "" })!!.body
        assertTrue(truncatedAliasBody.startsWith("Build #42 on project " + "🚀".repeat(63) + "\u2026 passed"))

        // Forced body truncation past 240 code points preserves valid UTF-16 surrogate pairs.
        val hugeDuration = "🚀".repeat(250)
        val bounded =
            NotificationMessageFormatter.formatBatch(listOf(single.copy(durationMillis = 1_000L)), { it }, { hugeDuration })!!
        assertEquals(NotificationMessageFormatter.MAX_BODY_CODE_POINTS, bounded.body.codePointCount(0, bounded.body.length))
        assertTrue(bounded.body.endsWith("\u2026"))
        for (idx in bounded.body.indices) {
            val ch = bounded.body[idx]
            if (ch.isHighSurrogate()) assertTrue(idx + 1 < bounded.body.length && bounded.body[idx + 1].isLowSurrogate())
            if (ch.isLowSurrogate()) assertTrue(idx > 0 && bounded.body[idx - 1].isHighSurrogate())
        }

        // Grouped summary uses all 6 outcomes in exact COMMANDS-10 order and leaks no aliases or branches.
        val group =
            listOf(
                cancelledQueue.copy(key = WatchEventKey("work", "Secret/A", "branch-a", RunRef.QueueId(1L))),
                single.copy(key = WatchEventKey("work", "Secret/B", "branch-b", RunRef.BuildNumber(2)), outcome = NotificationOutcome.NOT_BUILT),
                single.copy(key = WatchEventKey("work", "Secret/C", "branch-c", RunRef.BuildNumber(3)), outcome = NotificationOutcome.ABORTED),
                single.copy(key = WatchEventKey("work", "Secret/D", "branch-d", RunRef.BuildNumber(4)), outcome = NotificationOutcome.SUCCESS),
                single.copy(key = WatchEventKey("work", "Secret/E", "branch-e", RunRef.BuildNumber(5)), outcome = NotificationOutcome.UNSTABLE),
                single.copy(key = WatchEventKey("work", "Secret/F", "branch-f", RunRef.BuildNumber(6)), outcome = NotificationOutcome.FAILURE),
                single.copy(key = WatchEventKey("work", "Secret/G", "branch-g", RunRef.BuildNumber(7)), outcome = NotificationOutcome.FAILURE),
            )
        assertEquals(
            DesktopNotification("Jenkins CLI", "7 builds · 2 failed · 1 unstable · 1 succeeded · 1 aborted · 1 not built · 1 cancelled"),
            NotificationMessageFormatter.formatBatch(group, { it }, { "1s" }),
        )
    }

    @Test
    @Spec("COMMANDS-10")
    fun `fromTerminalRunStatus excludes active run states`() {
        assertNull(NotificationOutcome.fromTerminalRunStatus(RunStatus.QUEUED))
        assertNull(NotificationOutcome.fromTerminalRunStatus(RunStatus.RUNNING))
        assertEquals(NotificationOutcome.FAILURE, NotificationOutcome.fromTerminalRunStatus(RunStatus.FAILURE))
        assertEquals(NotificationOutcome.UNSTABLE, NotificationOutcome.fromTerminalRunStatus(RunStatus.UNSTABLE))
        assertEquals(NotificationOutcome.SUCCESS, NotificationOutcome.fromTerminalRunStatus(RunStatus.SUCCESS))
        assertEquals(NotificationOutcome.ABORTED, NotificationOutcome.fromTerminalRunStatus(RunStatus.ABORTED))
        assertEquals(NotificationOutcome.NOT_BUILT, NotificationOutcome.fromTerminalRunStatus(RunStatus.NOT_BUILT))
    }
}

package io.jnkscli.cli

import com.github.ajalt.clikt.testing.test
import io.jnkscli.core.model.DesktopNotification
import io.jnkscli.core.model.DesktopNotifier
import io.jnkscli.core.model.ExitCode
import io.jnkscli.core.model.NotificationDeliveryResult
import io.jnkscli.core.model.NotificationOutcome
import io.jnkscli.core.model.NotifyMode
import io.jnkscli.core.model.RunRef
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.WatchCompletionEvent
import io.jnkscli.core.model.WatchEventKey
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WatchNotificationOptionAndDispatcherTest {
    @Test
    @Spec("CLI-08")
    fun `invalid and repeated notify flags exit 10 before I O in both editions`() {
        val badInvocations =
            listOf(
                listOf("run", "watch", "--notify="),
                listOf("run", "watch", "--notify=success"),
                listOf("run", "watch", "--notify=ALL"),
                listOf("run", "watch", "--notify=Failure"),
                listOf("run", "watch", "--notify", "--notify"),
                listOf("run", "watch", "--notify=all", "--notify=failure"),
                listOf("run", "watch", "--notify", "--notify=all"),
                listOf("run", "watch", "--notify=failure", "--notify=failure"),
                listOf("run", "watch", "--notify", "all"),
                listOf("run", "watch", "--", "--notify"),
            )
        for (readOnly in listOf(false, true)) {
            for (args in badInvocations) {
                var notifierCalls = 0
                var clientCalls = 0
                val deps =
                    CliDependencies(
                        clientFactory = {
                            clientCalls++
                            error("client must not be constructed")
                        },
                        desktopNotifierFactory = {
                            notifierCalls++
                            error("notifier must not be constructed")
                        },
                    )
                val code = executeWithExitTrap(JnksCommand(deps = deps, readOnly = readOnly), args.toTypedArray())
                assertEquals(ExitCode.USAGE_OR_VALIDATION.code, code, "readOnly=$readOnly args=$args")
                assertEquals(0, notifierCalls, "readOnly=$readOnly args=$args")
                assertEquals(0, clientCalls, "readOnly=$readOnly args=$args")
            }
        }
    }

    @Test
    @Spec("CLI-08")
    fun `help and shell completions expose notify on run watch without treating it as separate-value option`() {
        for (readOnly in listOf(false, true)) {
            val help = JnksCommand(readOnly = readOnly).test(listOf("run", "watch", "--help"))
            assertEquals(0, help.statusCode)
            assertTrue(help.stdout.contains("--notify"))

            val ps = JnksCommand(readOnly = readOnly).test(listOf("completion", "powershell"))
            assertEquals(0, ps.statusCode)
            val watchCommandsLine = ps.stdout.lines().first { it.contains("'run watch' = @(") }
            assertTrue(watchCommandsLine.contains("'--notify'"), watchCommandsLine)
            val watchValueOptsLine = ps.stdout.lines().last { it.contains("'run watch' = @(") }
            assertFalse(watchValueOptsLine.contains("'--notify'"), "PowerShell must not treat --notify as consuming next arg: $watchValueOptsLine")

            for (shell in listOf("bash", "zsh", "fish")) {
                val res = JnksCommand(readOnly = readOnly).test(listOf("completion", shell))
                assertEquals(0, res.statusCode, "completion $shell failed")
                val expectedToken = if (shell == "fish") "-l notify" else "--notify"
                assertTrue(res.stdout.contains(expectedToken), "completion $shell missing $expectedToken")
            }
        }

        // Full edition `run start` must NOT expose or accept `--notify`.
        val startHelp = JnksCommand(readOnly = false).test(listOf("run", "start", "--help"))
        assertEquals(0, startHelp.statusCode)
        assertFalse(startHelp.stdout.contains("--notify"))
        assertEquals(ExitCode.USAGE_OR_VALIDATION.code, executeWithExitTrap(JnksCommand(readOnly = false), arrayOf("run", "start", "--notify", "service-a")))
    }

    @Test
    @Spec("CLI-09", "RELEASE-05")
    fun `dispatcher delivers lazily in FIFO order and warns once on failure without leaking secrets`() {
        val sent = CopyOnWriteArrayList<DesktopNotification>()
        val warnings = CopyOnWriteArrayList<String>()
        val factoryCalls = AtomicInteger(0)

        // Unused dispatcher never calls factory.
        val unused =
            WatchNotificationDispatcher(
                mode = NotifyMode.FAILURE,
                notifierFactory = {
                    factoryCalls.incrementAndGet()
                    error("must not be called")
                },
                onWarning = warnings::add,
            )
        unused.submitPass(listOf(sampleEvent(1, NotificationOutcome.SUCCESS)))
        unused.close()
        assertEquals(0, factoryCalls.get())
        assertTrue(warnings.isEmpty())

        // FIFO ordering across two passes.
        val ordered =
            WatchNotificationDispatcher(
                mode = NotifyMode.ALL,
                notifierFactory = {
                    factoryCalls.incrementAndGet()
                    object : DesktopNotifier {
                        override fun send(
                            notification: DesktopNotification,
                            timeoutMillis: Long,
                        ): NotificationDeliveryResult {
                            sent += notification
                            return NotificationDeliveryResult.Delivered
                        }
                    }
                },
                onWarning = warnings::add,
            )
        ordered.submitPass(listOf(sampleEvent(10, NotificationOutcome.FAILURE)))
        ordered.submitPass(listOf(sampleEvent(11, NotificationOutcome.SUCCESS)))
        ordered.close()
        assertEquals(1, factoryCalls.get())
        assertEquals(listOf("Build #10 on project svc failed", "Build #11 on project svc passed"), sent.map(DesktopNotification::body))
        assertTrue(warnings.isEmpty())

        // First failure disables further attempts and warns once with fixed message (no raw backend error).
        val failAttempts = AtomicInteger(0)
        val failWarnings = CopyOnWriteArrayList<String>()
        val failing =
            WatchNotificationDispatcher(
                mode = NotifyMode.ALL,
                notifierFactory = {
                    object : DesktopNotifier {
                        override fun send(
                            notification: DesktopNotification,
                            timeoutMillis: Long,
                        ): NotificationDeliveryResult {
                            failAttempts.incrementAndGet()
                            return NotificationDeliveryResult.Failed("token=super-secret-abc")
                        }
                    }
                },
                onWarning = failWarnings::add,
            )
        failing.submitPass(listOf(sampleEvent(1, NotificationOutcome.FAILURE)))
        failing.submitPass(listOf(sampleEvent(2, NotificationOutcome.FAILURE)))
        failing.close()
        assertEquals(1, failAttempts.get())
        assertEquals(listOf(WatchNotificationDispatcher.UNAVAILABLE_WARNING), failWarnings)
        assertFalse(failWarnings.single().contains("super-secret-abc"))
    }

    @Test
    @Spec("CLI-09", "RELEASE-05")
    fun `dispatcher bounds hung backend drain and cancels promptly on interrupt`() {
        val started = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val warnings = CopyOnWriteArrayList<String>()
        val hung =
            WatchNotificationDispatcher(
                mode = NotifyMode.ALL,
                notifierFactory = {
                    object : DesktopNotifier {
                        override fun send(
                            notification: DesktopNotification,
                            timeoutMillis: Long,
                        ): NotificationDeliveryResult {
                            started.countDown()
                            try {
                                Thread.sleep(10_000L)
                            } catch (_: InterruptedException) {
                                interrupted.countDown()
                                return NotificationDeliveryResult.Failed("interrupted")
                            }
                            return NotificationDeliveryResult.Delivered
                        }
                    }
                },
                onWarning = warnings::add,
                attemptTimeoutMillis = 150L,
                drainTimeoutMillis = 150L,
            )
        val submitStart = System.nanoTime()
        hung.submitPass(listOf(sampleEvent(1, NotificationOutcome.FAILURE)))
        val submitMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - submitStart)
        assertTrue(submitMs < 1_000L, "submitPass must not block polling, took ${submitMs}ms")
        assertTrue(started.await(2, TimeUnit.SECONDS))

        val closeStart = System.nanoTime()
        hung.close()
        val closeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closeStart)
        assertTrue(closeMs < 2_000L, "close() must obey bounded drain timeout, took ${closeMs}ms")
        assertTrue(interrupted.await(1, TimeUnit.SECONDS))
        assertEquals(listOf(WatchNotificationDispatcher.UNAVAILABLE_WARNING), warnings)

        // Interruption cancels promptly without emitting an unavailable warning.
        val intStarted = CountDownLatch(1)
        val intInterrupted = CountDownLatch(1)
        val intWarnings = CopyOnWriteArrayList<String>()
        val cancelling =
            WatchNotificationDispatcher(
                mode = NotifyMode.ALL,
                notifierFactory = {
                    object : DesktopNotifier {
                        override fun send(
                            notification: DesktopNotification,
                            timeoutMillis: Long,
                        ): NotificationDeliveryResult {
                            intStarted.countDown()
                            try {
                                Thread.sleep(10_000L)
                            } catch (_: InterruptedException) {
                                intInterrupted.countDown()
                            }
                            return NotificationDeliveryResult.Failed("cancelled")
                        }
                    }
                },
                onWarning = intWarnings::add,
                attemptTimeoutMillis = 5_000L,
                drainTimeoutMillis = 5_000L,
            )
        cancelling.submitPass(listOf(sampleEvent(9, NotificationOutcome.FAILURE)))
        assertTrue(intStarted.await(2, TimeUnit.SECONDS))
        val cancelStart = System.nanoTime()
        cancelling.cancelImmediately()
        val cancelMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelStart)
        assertTrue(cancelMs < 2_000L, "cancelImmediately must not wait for drain, took ${cancelMs}ms")
        assertTrue(intInterrupted.await(1, TimeUnit.SECONDS))
        assertTrue(intWarnings.isEmpty())
    }

    @Test
    @Spec("CLI-09", "RELEASE-05")
    fun `dispatcher handles queue exhaustion and factory exceptions cleanly`() {
        val gate = CountDownLatch(1)
        val queueWarnings = CopyOnWriteArrayList<String>()
        val smallQueue =
            WatchNotificationDispatcher(
                mode = NotifyMode.ALL,
                notifierFactory = {
                    object : DesktopNotifier {
                        override fun send(
                            notification: DesktopNotification,
                            timeoutMillis: Long,
                        ): NotificationDeliveryResult {
                            runCatching { gate.await(5, TimeUnit.SECONDS) }
                            return NotificationDeliveryResult.Delivered
                        }
                    }
                },
                onWarning = queueWarnings::add,
                maxQueued = 2,
                drainTimeoutMillis = 200L,
            )
        repeat(5) { idx ->
            smallQueue.submitPass(listOf(sampleEvent(idx + 1, NotificationOutcome.FAILURE)))
        }
        gate.countDown()
        smallQueue.close()
        assertEquals(listOf(WatchNotificationDispatcher.UNAVAILABLE_WARNING), queueWarnings)

        val initWarnings = CopyOnWriteArrayList<String>()
        val badFactory =
            WatchNotificationDispatcher(
                mode = NotifyMode.ALL,
                notifierFactory = { throw IllegalStateException("private-backend-detail") },
                onWarning = initWarnings::add,
            )
        badFactory.submitPass(listOf(sampleEvent(1, NotificationOutcome.FAILURE)))
        badFactory.submitPass(listOf(sampleEvent(2, NotificationOutcome.FAILURE)))
        badFactory.close()
        assertEquals(listOf(WatchNotificationDispatcher.UNAVAILABLE_WARNING), initWarnings)
        assertFalse(initWarnings.single().contains("private-backend-detail"))

        // Defense-in-depth: adversarial alias passed directly to dispatcher is sanitized via TerminalSanitizer.
        val sanitizedSent = CopyOnWriteArrayList<DesktopNotification>()
        val sanitizerDispatcher =
            WatchNotificationDispatcher(
                mode = NotifyMode.ALL,
                notifierFactory = {
                    object : DesktopNotifier {
                        override fun send(
                            notification: DesktopNotification,
                            timeoutMillis: Long,
                        ): NotificationDeliveryResult {
                            sanitizedSent += notification
                            return NotificationDeliveryResult.Delivered
                        }
                    }
                },
                onWarning = initWarnings::add,
            )
        sanitizerDispatcher.submitPass(
            listOf(
                WatchCompletionEvent(
                    key = WatchEventKey("work", "Platform/A", null, RunRef.BuildNumber(42)),
                    configuredJobAlias = "a\u001B]52;c;evil\u0007\u202Eb\nc",
                    ref = RunRef.BuildNumber(42),
                    outcome = NotificationOutcome.FAILURE,
                ),
            ),
        )
        sanitizerDispatcher.close()
        val body = sanitizedSent.single().body
        assertFalse(body.contains("\u001B"))
        assertFalse(body.contains("\u0007"))
        assertFalse(body.contains("\u202E"))
        assertFalse(body.contains("52;c;evil"))
        assertFalse(body.contains("\n"))
        assertEquals("Build #42 on project ab c failed", body)

        // Review #1: Error / LinkageError / CancellationException from backend disables delivery and warns once without leaking message.
        val errorWarnings = CopyOnWriteArrayList<String>()
        val errorAttempts = AtomicInteger(0)
        val throwingError =
            WatchNotificationDispatcher(
                mode = NotifyMode.ALL,
                notifierFactory = {
                    object : DesktopNotifier {
                        override fun send(
                            notification: DesktopNotification,
                            timeoutMillis: Long,
                        ): NotificationDeliveryResult {
                            errorAttempts.incrementAndGet()
                            throw UnsatisfiedLinkError("secret/path/libfoo.so")
                        }
                    }
                },
                onWarning = errorWarnings::add,
            )
        throwingError.submitPass(listOf(sampleEvent(1, NotificationOutcome.FAILURE)))
        throwingError.submitPass(listOf(sampleEvent(2, NotificationOutcome.FAILURE)))
        throwingError.close()
        assertEquals(1, errorAttempts.get())
        assertEquals(listOf(WatchNotificationDispatcher.UNAVAILABLE_WARNING), errorWarnings)
        assertFalse(errorWarnings.single().contains("libfoo"))

        // Review #2: Zero attempt budget warns once when queued notification is exhausted.
        val budgetWarnings = CopyOnWriteArrayList<String>()
        val zeroBudget =
            WatchNotificationDispatcher(
                mode = NotifyMode.ALL,
                notifierFactory = { error("must not call") },
                onWarning = budgetWarnings::add,
                attemptTimeoutMillis = 0L,
            )
        zeroBudget.submitPass(listOf(sampleEvent(1, NotificationOutcome.FAILURE)))
        zeroBudget.close()
        assertEquals(listOf(WatchNotificationDispatcher.UNAVAILABLE_WARNING), budgetWarnings)

        // Review #3: Per-attempt watchdog fires during watch (before close()) when backend ignores timeoutMillis.
        val attemptWarned = CountDownLatch(1)
        val attemptInterrupted = CountDownLatch(1)
        val liveWatchdogWarnings = CopyOnWriteArrayList<String>()
        val liveWatchdog =
            WatchNotificationDispatcher(
                mode = NotifyMode.ALL,
                notifierFactory = {
                    object : DesktopNotifier {
                        override fun send(
                            notification: DesktopNotification,
                            timeoutMillis: Long,
                        ): NotificationDeliveryResult {
                            try {
                                Thread.sleep(10_000L)
                            } catch (_: InterruptedException) {
                                attemptInterrupted.countDown()
                            }
                            return NotificationDeliveryResult.Delivered
                        }
                    }
                },
                onWarning = {
                    liveWatchdogWarnings += it
                    attemptWarned.countDown()
                },
                attemptTimeoutMillis = 150L,
                drainTimeoutMillis = 5_000L,
            )
        liveWatchdog.submitPass(listOf(sampleEvent(1, NotificationOutcome.FAILURE)))
        assertTrue(attemptWarned.await(2, TimeUnit.SECONDS), "attempt watchdog must warn before close()")
        assertTrue(attemptInterrupted.await(2, TimeUnit.SECONDS), "attempt watchdog must interrupt hung worker")
        liveWatchdog.close()
        assertEquals(listOf(WatchNotificationDispatcher.UNAVAILABLE_WARNING), liveWatchdogWarnings)
    }

    private fun sampleEvent(
        buildNumber: Int,
        outcome: NotificationOutcome,
    ): WatchCompletionEvent =
        WatchCompletionEvent(
            key = WatchEventKey("work", "Platform/Service-A", null, RunRef.BuildNumber(buildNumber)),
            configuredJobAlias = "svc",
            ref = RunRef.BuildNumber(buildNumber),
            outcome = outcome,
            durationMillis = null,
        )
}

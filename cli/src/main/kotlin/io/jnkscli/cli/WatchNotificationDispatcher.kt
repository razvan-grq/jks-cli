package io.jnkscli.cli

import io.jnkscli.core.model.DesktopNotification
import io.jnkscli.core.model.DesktopNotifier
import io.jnkscli.core.model.NotificationDeliveryResult
import io.jnkscli.core.model.NotificationMessageFormatter
import io.jnkscli.core.model.NotifyMode
import io.jnkscli.core.model.Spec
import io.jnkscli.core.model.WatchCompletionEvent
import io.jnkscli.core.model.WatchNotificationSelector
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Managed, ordered, bounded-resource dispatcher for foreground `run watch --notify` delivery
 * (`CLI-09`, `COMMANDS-10`, `RELEASE-05`).
 *
 * - Callers only select and enqueue under a short lock and never wait for OS delivery.
 * - A single daemon worker and timer watchdog are started lazily on the first eligible event and deliver in FIFO order.
 * - Each backend attempt is strictly bounded by [attemptTimeoutMillis] (even if a backend ignores its timeout argument)
 *   and shutdown drain by [drainTimeoutMillis] total.
 * - On first failure, timeout, budget exhaustion, or queue overflow, delivery is permanently disabled for the invocation,
 *   pending items are discarded, and [UNAVAILABLE_WARNING] is emitted once on stderr (even in quiet mode).
 * - On interruption ([cancelImmediately]), pending and in-flight work is cancelled promptly without waiting for drain.
 */
@Spec("CLI-09", "COMMANDS-10", "RELEASE-05")
internal class WatchNotificationDispatcher(
    mode: NotifyMode,
    private val notifierFactory: () -> DesktopNotifier,
    private val onWarning: (String) -> Unit,
    private val attemptTimeoutMillis: Long = DesktopNotifier.DEFAULT_TIMEOUT_MILLIS,
    private val drainTimeoutMillis: Long = DEFAULT_DRAIN_TIMEOUT_MILLIS,
    private val maxQueued: Int = DEFAULT_MAX_QUEUED,
    private val sanitizeText: (String) -> String = TerminalSanitizer::sanitizeCell,
    private val formatDuration: (Long) -> String = DurationParser::formatMillis,
) : AutoCloseable {
    init {
        require(maxQueued >= 1) { "maxQueued must be at least 1, got $maxQueued" }
    }

    private enum class State { ACTIVE, DRAINING, DISABLED, CLOSED }

    private sealed interface NextWork {
        data class Item(
            val notification: DesktopNotification,
            val budgetMillis: Long,
        ) : NextWork

        data object Exhausted : NextWork

        data object Stop : NextWork
    }

    private val selector = WatchNotificationSelector(mode)
    private val lock = ReentrantLock()
    private val condition = lock.newCondition()
    private val warningLock = Any()
    private val warned = AtomicBoolean(false)
    private val queue = ArrayDeque<DesktopNotification>(maxQueued)

    private var state: State = State.ACTIVE
    private var drainDeadlineNanos: Long? = null
    private var worker: Thread? = null
    private var watchdog: ScheduledExecutorService? = null
    private var shutdownHook: Thread? = null
    private var resolvedNotifier: DesktopNotifier? = null
    private var suppressedWarning: Boolean = false

    fun submitPass(passEvents: List<WatchCompletionEvent>) {
        if (passEvents.isEmpty()) return
        val selected = lock.withLock { selector.selectPassBatch(passEvents) }
        val notification =
            NotificationMessageFormatter.formatBatch(
                events = selected,
                sanitizeText = sanitizeText,
                formatDuration = formatDuration,
            ) ?: return
        enqueue(notification)
    }

    private fun enqueue(notification: DesktopNotification) {
        var shouldWarn = false
        lock.withLock {
            if (state != State.ACTIVE) return
            if (queue.size >= maxQueued) {
                state = State.DISABLED
                queue.clear()
                worker?.interrupt()
                condition.signalAll()
                shouldWarn = true
            } else {
                queue.addLast(notification)
                val started = ensureWorkerStartedLocked()
                if (!started) {
                    state = State.DISABLED
                    queue.clear()
                    shouldWarn = true
                }
                condition.signalAll()
            }
        }
        if (shouldWarn) {
            warnOnce()
        }
    }

    private fun ensureWorkerStartedLocked(): Boolean {
        if (worker != null) return true
        // RELEASE-05: register shutdown hook before starting the worker so JVM shutdown-in-progress never leaks an unhooked subprocess.
        val hook = registerShutdownHookLocked() ?: return false
        val thread =
            Thread(
                { runWorkerLoop() },
                "jnks-notify-dispatcher",
            ).apply {
                isDaemon = true
            }
        return try {
            thread.start()
            worker = thread
            true
        } catch (_: Throwable) {
            removeHookInstance(hook)
            shutdownHook = null
            false
        }
    }

    private fun registerShutdownHookLocked(): Thread? {
        shutdownHook?.let { return it }
        val hook =
            Thread(
                { cancelImmediately(unregisterHook = false) },
                "jnks-notify-shutdown",
            )
        return try {
            Runtime.getRuntime().addShutdownHook(hook)
            shutdownHook = hook
            hook
        } catch (_: IllegalStateException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    private fun removeShutdownHook() {
        val hook = lock.withLock { shutdownHook.also { shutdownHook = null } } ?: return
        removeHookInstance(hook)
    }

    private fun removeHookInstance(hook: Thread) {
        try {
            Runtime.getRuntime().removeShutdownHook(hook)
        } catch (_: IllegalStateException) {
            // Shutdown already started; hook cannot be removed.
        } catch (_: SecurityException) {
            // Restricted runtime; ignore during teardown.
        }
    }

    private fun ensureWatchdogLocked(): ScheduledExecutorService? {
        watchdog?.let { return it }
        return try {
            Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "jnks-notify-watchdog").apply { isDaemon = true }
            }.also { watchdog = it }
        } catch (_: Throwable) {
            null
        }
    }

    private fun runWorkerLoop() {
        while (processNextWorkItem()) {
            // Drain FIFO until stopped, exhausted, or a delivery attempt fails.
        }
    }

    private fun processNextWorkItem(): Boolean =
        when (val next = takeNextOrStop()) {
            NextWork.Stop -> false
            NextWork.Exhausted -> {
                disableAndWarn()
                false
            }
            is NextWork.Item -> {
                val delivered = deliverWithAttemptDeadline(next.notification, next.budgetMillis) is NotificationDeliveryResult.Delivered
                if (!delivered) disableAndWarn()
                delivered
            }
        }

    private fun disableAndWarn() {
        if (disableAndClear(interruptWorker = false, suppressWarning = false)) {
            warnOnce()
        }
    }

    private fun takeNextOrStop(): NextWork =
        lock.withLock {
            if (!awaitQueuedItemLocked()) return@withLock NextWork.Stop
            dequeueWithBudgetLocked()
        }

    private fun awaitQueuedItemLocked(): Boolean {
        while (queue.isEmpty()) {
            if (!canWaitForWorkLocked()) {
                disableIfOpenLocked()
                return false
            }
            try {
                condition.await()
            } catch (_: InterruptedException) {
                disableIfOpenLocked()
                return false
            }
        }
        return true
    }

    private fun dequeueWithBudgetLocked(): NextWork {
        if (!canDeliverLocked() || Thread.currentThread().isInterrupted) {
            queue.clear()
            return NextWork.Stop
        }
        val item = queue.removeFirst()
        val budgetMs = computeAttemptBudgetMillisLocked()
        if (budgetMs <= 0L) {
            queue.clear()
            return NextWork.Exhausted
        }
        return NextWork.Item(item, budgetMs)
    }

    private fun canWaitForWorkLocked(): Boolean = state == State.ACTIVE && !Thread.currentThread().isInterrupted

    private fun disableIfOpenLocked() {
        if (state != State.CLOSED) {
            state = State.DISABLED
            queue.clear()
        }
    }

    private fun computeAttemptBudgetMillisLocked(): Long {
        if (attemptTimeoutMillis <= 0L) return 0L
        val deadline = drainDeadlineNanos ?: return attemptTimeoutMillis
        val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
        return minOf(attemptTimeoutMillis, remainingMs)
    }

    private sealed interface ScheduleResult {
        data class Scheduled(
            val future: ScheduledFuture<*>,
        ) : ScheduleResult

        data object NotDeliverable : ScheduleResult

        data object Failed : ScheduleResult
    }

    private fun deliverWithAttemptDeadline(
        notification: DesktopNotification,
        timeoutMillis: Long,
    ): NotificationDeliveryResult {
        val currentThread = Thread.currentThread()
        val attemptTimedOut = AtomicBoolean(false)
        val attemptFinished = AtomicBoolean(false)
        val timerFuture =
            when (val scheduled = scheduleAttemptTimeout(currentThread, timeoutMillis, attemptTimedOut, attemptFinished)) {
                is ScheduleResult.Scheduled -> scheduled.future
                ScheduleResult.NotDeliverable -> return NotificationDeliveryResult.Failed("cancelled")
                ScheduleResult.Failed -> return NotificationDeliveryResult.Failed("watchdog unavailable")
            }
        return try {
            val outcome = deliverSafely(notification, timeoutMillis)
            if (attemptTimedOut.get()) {
                NotificationDeliveryResult.Failed("attempt timed out")
            } else {
                outcome
            }
        } finally {
            attemptFinished.set(true)
            timerFuture.cancel(false)
            // Clear any late interrupt raised by the attempt watchdog after delivery returned.
            if (attemptTimedOut.get()) {
                Thread.interrupted()
            }
        }
    }

    private fun scheduleAttemptTimeout(
        workerThread: Thread,
        timeoutMillis: Long,
        attemptTimedOut: AtomicBoolean,
        attemptFinished: AtomicBoolean,
    ): ScheduleResult {
        val exec =
            lock.withLock {
                if (!canDeliverLocked()) return ScheduleResult.NotDeliverable
                ensureWatchdogLocked() ?: return ScheduleResult.Failed
            }
        return try {
            val future =
                exec.schedule(
                    {
                        if (attemptFinished.get()) return@schedule
                        attemptTimedOut.set(true)
                        val shouldWarn = disableAndClear(interruptWorker = false, suppressWarning = false)
                        if (shouldWarn) {
                            workerThread.interrupt()
                            warnOnce()
                        } else if (lock.withLock { state != State.CLOSED }) {
                            workerThread.interrupt()
                        }
                    },
                    timeoutMillis,
                    TimeUnit.MILLISECONDS,
                )
            ScheduleResult.Scheduled(future)
        } catch (_: Throwable) {
            ScheduleResult.Failed
        }
    }

    private fun deliverSafely(
        notification: DesktopNotification,
        timeoutMillis: Long,
    ): NotificationDeliveryResult {
        if (!canDeliverNow()) {
            return NotificationDeliveryResult.Failed("cancelled")
        }
        val notifier =
            try {
                resolveNotifier()
            } catch (_: Throwable) {
                return NotificationDeliveryResult.Failed("notifier init failed")
            }
        if (notifier == null || !canDeliverNow()) {
            return NotificationDeliveryResult.Failed("cancelled")
        }
        return try {
            notifier.send(notification, timeoutMillis = timeoutMillis)
        } catch (_: Throwable) {
            NotificationDeliveryResult.Failed("delivery failed")
        }
    }

    private fun resolveNotifier(): DesktopNotifier? {
        lock.withLock {
            if (!canDeliverLocked()) return null
            resolvedNotifier?.let { return it }
        }
        val created = notifierFactory()
        return lock.withLock {
            if (!canDeliverLocked()) {
                null
            } else {
                resolvedNotifier = created
                created
            }
        }
    }

    private fun canDeliverNow(): Boolean =
        !Thread.currentThread().isInterrupted && lock.withLock { canDeliverLocked() }

    private fun canDeliverLocked(): Boolean = state == State.ACTIVE || state == State.DRAINING

    /**
     * Cancels pending and in-flight delivery promptly on watch cancellation/interruption without waiting
     * for the normal drain window or emitting a spurious unavailable warning (`RELEASE-05`, `CLI-09`).
     */
    fun cancelImmediately() = cancelImmediately(unregisterHook = true)

    private fun cancelImmediately(unregisterHook: Boolean) {
        val activeWorker: Thread?
        val activeWatchdog: ScheduledExecutorService?
        lock.withLock {
            suppressedWarning = true
            state = State.CLOSED
            queue.clear()
            activeWorker = worker
            activeWatchdog = watchdog
            watchdog = null
            activeWorker?.interrupt()
            condition.signalAll()
        }
        activeWatchdog?.shutdownNow()
        if (activeWorker != null && activeWorker.isAlive && !Thread.currentThread().isInterrupted) {
            try {
                activeWorker.join(INTERRUPT_REAP_JOIN_MILLIS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        if (unregisterHook) {
            removeShutdownHook()
        }
    }

    /**
     * Drains queued notifications within [drainTimeoutMillis] total. If the deadline expires,
     * disables delivery, cancels pending/in-flight work, and emits one warning (`RELEASE-05`).
     */
    override fun close() {
        val activeWorker: Thread?
        val activeWatchdog: ScheduledExecutorService?
        val deadlineNanos: Long
        lock.withLock {
            if (state == State.CLOSED) return
            activeWorker = worker
            activeWatchdog = watchdog
            if (state == State.ACTIVE) {
                state = State.DRAINING
            }
            deadlineNanos = computeSaturatingDeadlineNanos(System.nanoTime(), drainTimeoutMillis)
            drainDeadlineNanos = deadlineNanos
            condition.signalAll()
        }

        try {
            if (activeWorker == null) {
                return
            }

            val finished = awaitWorkerUntil(activeWorker, deadlineNanos)
            if (!finished) {
                if (disableAndClear(interruptWorker = true, suppressWarning = false)) {
                    warnOnce()
                }
            }
        } finally {
            // Atomically drain any watchdog created during DRAINING so no ScheduledExecutorService ever leaks.
            val currentWatchdog =
                lock.withLock {
                    state = State.CLOSED
                    queue.clear()
                    condition.signalAll()
                    watchdog.also { watchdog = null }
                }
            activeWatchdog?.shutdownNow()
            if (currentWatchdog != null && currentWatchdog !== activeWatchdog) {
                currentWatchdog.shutdownNow()
            }
            removeShutdownHook()
        }
    }

    private fun awaitWorkerUntil(
        thread: Thread,
        deadlineNanos: Long,
    ): Boolean {
        while (thread.isAlive) {
            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0L) return false
            val waitMillis = TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L)
            try {
                thread.join(waitMillis)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                disableAndClear(interruptWorker = true, suppressWarning = true)
                return false
            }
        }
        return true
    }

    private fun disableAndClear(
        interruptWorker: Boolean,
        suppressWarning: Boolean,
    ): Boolean =
        lock.withLock {
            if (suppressWarning) {
                suppressedWarning = true
            }
            if (state == State.CLOSED) {
                return@withLock false
            }
            val shouldEmit = !suppressedWarning
            state = State.DISABLED
            queue.clear()
            if (interruptWorker) {
                worker?.interrupt()
            }
            condition.signalAll()
            shouldEmit
        }

    // Lock order is strictly warningLock -> lock to prevent a spurious warning after cancelImmediately().
    private fun warnOnce() {
        synchronized(warningLock) {
            val suppressed = lock.withLock { suppressedWarning }
            if (suppressed) return
            if (warned.compareAndSet(false, true)) {
                onWarning(UNAVAILABLE_WARNING)
            }
        }
    }

    private fun computeSaturatingDeadlineNanos(
        nowNanos: Long,
        timeoutMillis: Long,
    ): Long {
        val safeMillis = timeoutMillis.coerceAtLeast(0L)
        val deltaNanos =
            if (safeMillis > Long.MAX_VALUE / NANOS_PER_MILLI) {
                Long.MAX_VALUE / 2
            } else {
                safeMillis * NANOS_PER_MILLI
            }
        return nowNanos + deltaNanos
    }

    companion object {
        const val UNAVAILABLE_WARNING: String = "Desktop notifications unavailable. Watch results are unchanged."
        const val DEFAULT_DRAIN_TIMEOUT_MILLIS: Long = 2_000L
        const val DEFAULT_MAX_QUEUED: Int = 16
        private const val NANOS_PER_MILLI: Long = 1_000_000L
        private const val INTERRUPT_REAP_JOIN_MILLIS: Long = 150L
    }
}

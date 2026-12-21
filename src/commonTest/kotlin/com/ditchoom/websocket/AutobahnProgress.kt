package com.ditchoom.websocket

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * How long an Autobahn run may go without ANY progress (a case connecting, an echoed message, a
 * case finishing) before it is declared stalled.
 *
 * The slowest single gap between two progress events observed in the local JVM and Node runs
 * (see the AUTOBAHN_TIMING lines and the commit message) is a few seconds: the 1s-delayed
 * fragments of cases 6.4.x, and the CPython chopped-send cases 9.x, whose synchronous chop loop
 * blocks the fuzzingserver reactor. The Kotlin/Native compression cases are ~10x slower than
 * JVM, so the limit is set at 120 s: more than an order of magnitude above the slowest observed
 * gap, yet still two orders below the workflow's outer `timeout-minutes`.
 */
internal val autobahnIdleLimit: Duration = 120.seconds

/** Progress channel carried in the coroutine context of a test run by [runAutobahnTest]. */
internal class AutobahnProgress(
    val ticks: Channel<Unit>,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<AutobahnProgress>
}

/** Records that the current Autobahn run made progress; a no-op outside [runAutobahnTest]. */
internal suspend fun reportProgress() {
    currentCoroutineContext()[AutobahnProgress]?.ticks?.trySend(Unit)
}

/** Thrown when an Autobahn run made no progress for [idle]. */
internal class AutobahnStalledException(
    idle: Duration,
) : IllegalStateException("Autobahn run made no progress for $idle (no case connected, echoed or finished)")

/**
 * Runs [block] and fails it only if it makes no progress for [idle]. Unlike a wall-clock limit,
 * this never trips on a slow-but-working runner: every echoed message or finished case rearms it.
 */
internal suspend fun withNoProgressWatchdog(
    idle: Duration = autobahnIdleLimit,
    block: suspend CoroutineScope.() -> Unit,
) {
    val ticks = Channel<Unit>(Channel.CONFLATED)
    coroutineScope {
        val body = launch(AutobahnProgress(ticks)) { block() }
        val watchdog =
            launch {
                while (true) {
                    withTimeoutOrNull(idle) { ticks.receive() } ?: throw AutobahnStalledException(idle)
                }
            }
        body.join()
        watchdog.cancel()
    }
}

/**
 * Test runner for the live Autobahn suites: no wall-clock cap on the test itself (the workflow's
 * `timeout-minutes` stays the outer bound), failing instead when [withNoProgressWatchdog] sees
 * no progress for [autobahnIdleLimit].
 */
internal fun runAutobahnTest(
    count: Int = 1,
    block: suspend CoroutineScope.() -> Unit,
) = runTestNoTimeSkipping(count = count, timeout = Duration.INFINITE) { withNoProgressWatchdog(block = block) }

package dev.dickey.hearth

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout

// A generous default: these conditions are produced by in-process fakes within milliseconds, but a loaded CI
// runner can stall threads for seconds. The timeout only bounds how long a genuinely broken wait takes to
// report; a tighter wall-clock budget here only made tests flaky, never caught anything sooner.
suspend fun eventually(timeoutMs: Long = 30_000, what: String = "condition", cond: () -> Boolean) {
    try { withTimeout(timeoutMs) { while (!cond()) delay(20) } } catch (e: kotlinx.coroutines.TimeoutCancellationException) { throw AssertionError("timed out waiting for $what") }
}

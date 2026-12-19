package dev.dickey.hearth

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout

suspend fun eventually(timeoutMs: Long = 5_000, what: String = "condition", cond: () -> Boolean) {
    try { withTimeout(timeoutMs) { while (!cond()) delay(20) } } catch (e: kotlinx.coroutines.TimeoutCancellationException) { throw AssertionError("timed out waiting for $what") }
}

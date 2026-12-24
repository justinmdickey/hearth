package dev.dickey.hearth

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout

// A generous default: these conditions are produced by in-process fakes within milliseconds, but a loaded CI
// runner can stall threads for seconds. The timeout only bounds how long a genuinely broken wait takes to
// report; a tighter wall-clock budget here only made tests flaky, never caught anything sooner.
suspend fun eventually(timeoutMs: Long = 30_000, what: String = "condition", cond: () -> Boolean) {
    try { withTimeout(timeoutMs) { while (!cond()) delay(20) } } catch (e: kotlinx.coroutines.TimeoutCancellationException) { throw AssertionError("timed out waiting for $what") }
}

/**
 * What is on the disk at this moment, in a folder of its own: the app that is closed here leaves exactly this behind. In a
 * test the closed app is only cancelled, and it can still hear its socket close before that reaches it and write one more
 * thing ("no answer: back in the box"). A process that is killed writes nothing more, so the next app must not find it.
 */
fun diskNow(from: java.io.File, to: java.io.File): java.io.File {
    for (f in from.listFiles().orEmpty().filter { it.isFile && !it.name.endsWith(".tmp") }) try { java.io.File(to, f.name).writeBytes(f.readBytes()) } catch (_: java.io.FileNotFoundException) {}
    return to
}

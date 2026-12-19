package dev.dickey.hearth.net

import kotlin.random.Random

/** Reconnect delays: 1 s doubling to 30 s, with up to 20% jitter. */
class Backoff(private val baseMs: Long = 1_000, private val maxMs: Long = 30_000, private val random: Random = Random.Default) {
    private var attempt = 0
    fun next(): Long {
        val raw = (baseMs shl attempt.coerceAtMost(10)).coerceAtMost(maxMs)
        attempt++
        return raw + (raw * 0.2 * random.nextDouble()).toLong()
    }
    fun reset() { attempt = 0 }
    val attempts get() = attempt
}

package dev.dickey.hearth.voice

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

object VoiceLogic {
    /** Accepts a base address or a full endpoint. [leaf] is what is asked for: "audio/transcriptions", "audio/speech", "models". */
    fun endpoint(address: String, leaf: String = "audio/transcriptions"): String? {
        val a = address.trim().trimEnd('/')
        if (a.isEmpty()) return null
        val full = if (a.contains("://")) a else "https://$a"
        // The full address of one call leads to its neighbors too.
        val withScheme = LEAVES.firstOrNull { it != leaf && full.endsWith("/$it") }?.let { full.removeSuffix("/$it") } ?: full
        return when {
            withScheme.endsWith("/$leaf") -> withScheme
            withScheme.endsWith("/v1") -> "$withScheme/$leaf"
            else -> "$withScheme/v1/$leaf"
        }
    }

    private val LEAVES = listOf("audio/transcriptions", "audio/speech")

    /** What is worth saying aloud: no code blocks, links as their text, no markup characters. */
    fun speakable(markdown: String): String {
        var t = markdown.replace(Regex("```[\\s\\S]*?```"), " ")
        t = t.replace(Regex("`([^`]*)`"), "$1").replace(Regex("\\[([^\\]]*)]\\([^)]*\\)"), "$1")
        t = t.replace(Regex("(?m)^\\s{0,3}(#{1,6}|[-*+>]|\\d+[.)])\\s+"), "").replace(Regex("[*_~#]+"), "")
        return t.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(". ").replace(Regex("\\.\\s*\\.+"), ".").replace(Regex("\\s+"), " ").trim()
    }

    /** Sentences grouped into pieces of at most [max] characters, so the first words play while the rest is made. */
    fun chunks(text: String, max: Int = 280): List<String> {
        val sentences = text.split(Regex("(?<=[.!?])\\s+")).filter { it.isNotBlank() }
        val out = ArrayList<String>(); val cur = StringBuilder()
        for (s0 in sentences) {
            var s = s0
            while (s.length > max) { val cut = s.lastIndexOf(' ', max).let { if (it <= 0) max else it }; if (cur.isNotEmpty()) { out += cur.toString(); cur.setLength(0) }; out += s.substring(0, cut).trim(); s = s.substring(cut).trim() }
            if (cur.isNotEmpty() && cur.length + 1 + s.length > max) { out += cur.toString(); cur.setLength(0) }
            if (cur.isNotEmpty()) cur.append(' '); cur.append(s)
        }
        if (cur.isNotEmpty()) out += cur.toString()
        return out
    }

    /** RMS of 16-bit little-endian PCM, 0..1. */
    fun level(pcm: ByteArray, len: Int): Float {
        if (len < 2) return 0f
        val sb = ByteBuffer.wrap(pcm, 0, len).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        var sum = 0.0; val n = sb.remaining()
        for (i in 0 until n) { val v = sb.get(i) / 32768.0; sum += v * v }
        return sqrt(sum / n.coerceAtLeast(1)).toFloat()
    }

    fun wav(pcm: ByteArray, sampleRate: Int = 16_000): ByteArray = wavHeader(pcm.size, sampleRate) + pcm

    fun wavHeader(size: Int, sampleRate: Int = 16_000): ByteArray {
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()); h.putInt(36 + size); h.put("WAVE".toByteArray()); h.put("fmt ".toByteArray())
        h.putInt(16); h.putShort(1); h.putShort(1); h.putInt(sampleRate); h.putInt(sampleRate * 2); h.putShort(2); h.putShort(16)
        h.put("data".toByteArray()); h.putInt(size)
        return h.array()
    }

    fun timer(ms: Long): String { val s = ms / 1000; return "%d:%02d".format(s / 60, s % 60) }
}

/** Decides when a spoken turn is over: some speech, then a pause. */
class Endpointer(private val threshold: Float = 0.02f, private val silenceMs: Long = 1_300, private val maxMs: Long = 60_000) {
    private var heard = false
    private var quietSince = -1L
    fun feed(level: Float, nowMs: Long, startMs: Long): Boolean {
        if (level >= threshold) { heard = true; quietSince = -1 } else if (heard && quietSince < 0) quietSince = nowMs
        return (heard && quietSince >= 0 && nowMs - quietSince >= silenceMs) || nowMs - startMs >= maxMs
    }
    val heardSpeech get() = heard
}

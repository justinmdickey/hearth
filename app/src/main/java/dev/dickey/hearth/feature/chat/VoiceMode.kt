package dev.dickey.hearth.feature.chat

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.dickey.hearth.voice.Endpointer
import dev.dickey.hearth.voice.MicInput
import dev.dickey.hearth.voice.SpeechOut
import dev.dickey.hearth.voice.SpeechToText
import dev.dickey.hearth.ui.components.HIcon
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.TextAction
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull

enum class VoicePhase(val word: String) { Listening("Listening"), Thinking("Thinking"), Speaking("Speaking"), Muted("Muted") }

data class VoiceUi(
    val phase: VoicePhase = VoicePhase.Listening,
    val yours: String = "",
    val reply: String = "",
    val muted: Boolean = false,
    val level: Float = 0f,
    val error: String? = null,
    /** How much of [reply] has been spoken, 0..1: the spoken part is drawn bright, the rest grey. */
    val spoken: Float = 0f,
    /** What the reply holds that can't be said ("Table and chart"): one quiet row. */
    val holds: String? = null,
)

/**
 * Live chat: a hands-free spoken conversation, like a phone call. Listen until a pause (energy VAD), transcribe, send the text
 * as a prompt, speak the reply. Speaking over the reply, or tapping, stops it at once (barge-in) and what you say next is the next turn.
 */
class VoiceModeController(
    private val chat: ChatController,
    private val scope: CoroutineScope,
    private val mic: MicInput,
    private val stt: SpeechToText,
    private val speech: SpeechOut,
    private val replyTimeoutMs: Long = 10 * 60_000L,
    private val errorPauseMs: Long = 1_500,
) {
    private val _ui = MutableStateFlow(VoiceUi())
    val ui: StateFlow<VoiceUi> = _ui.asStateFlow()
    private var job: Job? = null
    @Volatile private var speaking: Job? = null

    fun start() {
        if (job?.isActive == true) return
        _ui.value = VoiceUi()
        liveFrom = chat.state.value.transcript.items.size; liveAt = System.currentTimeMillis()
        job = scope.launch {
            var carried: ByteArray? = null          // the words that interrupted the last reply
            while (isActive) {
                if (_ui.value.muted && carried == null) { _ui.update { it.copy(phase = VoicePhase.Muted, level = 0f) }; delay(150); continue }
                val wav = carried ?: listen()
                carried = null
                if (wav == null) continue
                _ui.update { it.copy(phase = VoicePhase.Thinking, level = 0f) }
                val text = try { stt.transcribe(wav) } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    fail(e.message ?: "Couldn't transcribe"); continue
                }
                if (text.isBlank()) continue
                _ui.update { it.copy(yours = text, reply = "", error = null) }
                val before = chat.lastAssistantText()
                if (!chat.send(text)) { fail("Couldn't send"); continue }
                val raw = awaitReply(before) ?: continue
                val say = dev.dickey.hearth.reply.ReplySpeech.speak(raw)
                _ui.update { it.copy(reply = say, spoken = 0f, holds = dev.dickey.hearth.reply.ReplySpeech.label(raw)) }
                carried = speakWithBargeIn(say)
            }
        }
    }

    private suspend fun fail(line: String) { _ui.update { it.copy(error = line, level = 0f) }; delay(errorPauseMs) }

    private suspend fun listen(): ByteArray? {
        _ui.update { it.copy(phase = VoicePhase.Listening, error = null) }
        val ep = Endpointer()
        val wav = mic.record({ lv -> _ui.update { it.copy(level = lv) } }, { lv, now, start -> _ui.value.muted || ep.feed(lv, now, start) })
        _ui.update { it.copy(level = 0f) }
        if (wav == null) { fail("Couldn't hear you"); return null }
        return if (ep.heardSpeech && !_ui.value.muted) wav else null
    }

    /** Plays the reply while still listening. Returns the interrupting utterance, or null when the reply played out (or a tap stopped it). */
    private suspend fun speakWithBargeIn(reply: String): ByteArray? = coroutineScope {
        _ui.update { it.copy(phase = VoicePhase.Speaking, error = null) }
        val ep = Endpointer(threshold = BARGE_THRESHOLD)
        val barged = java.util.concurrent.atomic.AtomicBoolean(false)
        val say = launch {
            try { speech.speak(reply) { f -> _ui.update { it.copy(spoken = f) } } } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; _ui.update { it.copy(error = e.message ?: "Couldn't speak") } }
        }
        speaking = say
        val rec = async {
            mic.record({ lv -> _ui.update { it.copy(level = lv) } }, { lv, now, start ->
                if (_ui.value.muted) false else {
                    val stop = ep.feed(lv, now, start)
                    if (ep.heardSpeech && say.isActive) { barged.set(true); say.cancel() }
                    stop && barged.get()
                }
            })
        }
        say.invokeOnCompletion { if (!barged.get()) rec.cancel() }
        val wav = try { rec.await() } catch (e: kotlinx.coroutines.CancellationException) { if (!isActive) throw e; null }
        speaking = null
        _ui.update { it.copy(level = 0f) }
        if (barged.get()) wav else null
    }

    private suspend fun awaitReply(before: String?): String? {
        withTimeoutOrNull(replyTimeoutMs) {
            withTimeoutOrNull(15_000) { chat.state.first { it.transcript.running } }
            chat.state.first { !it.transcript.running }
        } ?: return null
        val t = chat.lastAssistantText()
        return if (t != null && t != before) t else null
    }

    /** A tap while it speaks: stop talking and listen. */
    fun interrupt() { speaking?.cancel() }
    fun toggleMute() = _ui.update { it.copy(muted = !it.muted) }
    fun end() { job?.cancel(); job = null; speaking?.cancel(); markLive() }

    private var liveFrom: Int? = null
    private var liveAt = 0L
    private fun markLive() {
        val from = liveFrom ?: return
        liveFrom = null
        chat.markLive(from, ((System.currentTimeMillis() - liveAt) / 60_000.0).let { kotlin.math.ceil(it).toInt().coerceAtLeast(1) })
    }

    companion object { const val BARGE_THRESHOLD = 0.06f }
}

@Composable
fun VoiceModeContent(ui: VoiceUi, configured: Boolean, onMute: () -> Unit, onEnd: () -> Unit, onOpenSettings: () -> Unit = {}, onInterrupt: () -> Unit = {}) {
    val c = Hearth.colors
    Column(Modifier.fillMaxSize().background(c.background).padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(Modifier.weight(1f).fillMaxWidth().padding(top = 32.dp), verticalArrangement = Arrangement.Bottom) {
            if (!configured) {
                Text("Live chat isn't set up", style = HearthType.title, color = c.textSecondary, modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp))
                Box(Modifier.fillMaxWidth()) { TextAction("Open settings", onOpenSettings) }
            } else if (ui.reply.isNotEmpty()) {
                // it answers: what you asked, small; the answer large, bright where it has been said and grey where it hasn't
                if (ui.yours.isNotEmpty()) Text(ui.yours, style = HearthType.body, color = c.textMuted, modifier = Modifier.padding(bottom = 12.dp))
                val cut = (ui.reply.length * ui.spoken).toInt().coerceIn(0, ui.reply.length)
                val say = androidx.compose.ui.text.buildAnnotatedString {
                    append(ui.reply)
                    addStyle(androidx.compose.ui.text.SpanStyle(color = if (ui.phase == VoicePhase.Speaking || ui.spoken >= 1f) c.textMuted else c.text), cut, ui.reply.length)
                }
                Text(say, style = HearthType.title.copy(fontSize = 26.sp, lineHeight = 34.sp), color = c.text)
                if (ui.holds != null) Row(Modifier.padding(top = 20.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HIcon(HIcons.Doc, null, c.textMuted, size = 16.dp); Text(ui.holds, style = HearthType.body, color = c.textMuted)
                }
            } else if (ui.yours.isNotEmpty()) {
                Text(ui.yours, style = HearthType.title.copy(fontSize = 26.sp, lineHeight = 34.sp), color = c.text)
            }
        }
        Box(Modifier.padding(top = 24.dp).clickable(onClickLabel = "Stop talking", onClick = onInterrupt)) { Breathing(ui, c.accentText) }
        Text(
            ui.error ?: (if (ui.phase == VoicePhase.Speaking) "Speaking · talk to interrupt" else ui.phase.word), style = HearthType.body,
            color = if (ui.error != null) c.error else c.textSecondary, modifier = Modifier.padding(top = 12.dp),
        )
        Row(Modifier.padding(top = 28.dp, bottom = 32.dp), horizontalArrangement = Arrangement.spacedBy(40.dp), verticalAlignment = Alignment.Top) {
            Labelled("Mute") { RoundControl(56, if (ui.muted) c.accent else c.raised, "Mute", onMute) { HIcon(HIcons.Mic, null, if (ui.muted) c.onAccent else c.text) } }
            Labelled("End") { RoundControl(56, c.text, "End", onEnd) { HIcon(HIcons.Close, null, c.background) } }
        }
    }
}

@Composable
private fun Labelled(label: String, content: @Composable () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) { content(); Text(label, style = HearthType.caption, color = Hearth.colors.textSecondary) }
}

@Composable
private fun RoundControl(size: Int, fill: androidx.compose.ui.graphics.Color, label: String, onClick: () -> Unit, content: @Composable () -> Unit) {
    Box(Modifier.size(size.dp).clip(CircleShape).background(fill).clickable(onClickLabel = label, onClick = onClick), contentAlignment = Alignment.Center) { content() }
}

/** The arch mark, breathing; it swells with your voice while listening. */
@Composable
private fun Breathing(ui: VoiceUi, color: androidx.compose.ui.graphics.Color) {
    val t = rememberInfiniteTransition(label = "breathe")
    val k by t.animateFloat(0.94f, 1.06f, infiniteRepeatable(tween(1800), RepeatMode.Reverse), label = "k")
    val live = if (ui.phase == VoicePhase.Listening) (ui.level * 3f).coerceAtMost(0.25f) else 0f
    Box(Modifier.size(120.dp).scale(k + live).alpha(if (ui.phase == VoicePhase.Muted) 0.4f else 1f), contentAlignment = Alignment.Center) {
        HIcon(HIcons.Arch, "Hearth", color, size = 96.dp)
    }
}

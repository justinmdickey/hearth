package dev.dickey.hearth.voice

import dev.dickey.hearth.net.arr
import dev.dickey.hearth.net.bool
import dev.dickey.hearth.net.str
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transformWhile
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A speech to text model the server knows. [live]: words appear while the person speaks; only those can be used for dictation. */
data class SttModel(val id: String, val label: String, val provider: String, val live: Boolean)

/** [unreachable]: providers that could not be asked now; their models may be missing from [models]. */
data class SttModelList(val models: List<SttModel> = emptyList(), val unreachable: List<String> = emptyList()) {
    companion object {
        fun of(o: JsonObject) = SttModelList(
            o.arr("models")?.mapNotNull { e ->
                val m = e as? JsonObject ?: return@mapNotNull null
                val id = m.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                SttModel(id, m.str("label")?.takeIf { it.isNotBlank() } ?: id, m.str("provider")?.takeIf { it.isNotBlank() } ?: "Other", m.bool("live") == true)
            }.orEmpty().distinctBy { it.id },
            o.arr("unreachable")?.mapNotNull { (it as? JsonPrimitive)?.content?.takeIf { n -> n.isNotBlank() } }.orEmpty(),
        )
    }
}

/** What a profile dictates with. Nothing stored (null) means the person never chose: the app does what it always did. */
sealed interface SttChoice {
    /** The server chooses. */
    data object Default : SttChoice
    /** The app's own speech address: one answer after the person stops. */
    data object Own : SttChoice
    /** Name and provider are kept so the choice can be shown offline, and named when it is gone. */
    data class Model(val id: String, val label: String, val provider: String = "") : SttChoice

    companion object {
        fun pack(c: SttChoice): String = when (c) {
            Default -> "default"; Own -> "own"
            is Model -> listOf("model", c.id, c.label, c.provider).joinToString("\n") { it.replace('\n', ' ') }
        }
        fun unpack(s: String?): SttChoice? = when {
            s == null -> null
            s == "default" -> Default
            s == "own" -> Own
            s.startsWith("model\n") -> s.split("\n").let { p -> p.getOrNull(1)?.takeIf { it.isNotBlank() }?.let { Model(it, p.getOrNull(2)?.takeIf { l -> l.isNotBlank() } ?: it, p.getOrNull(3).orEmpty()) } }
            else -> null
        }
    }
}

object SttModelLogic {
    const val DEFAULT = "Server default"
    const val WORKING = "Transcribing"
    const val OWN = "Own address"
    /** More rows than this and the picker has a search field. */
    const val SEARCH_FROM = 12

    /**
     * What a dictation really uses. [feature]: does the server take a model (null = not known yet: the stored choice is honored).
     * Without the feature the choice does not count: the own address when there is one, else the server's own live model.
     */
    fun effective(feature: Boolean?, stored: SttChoice?, ownAddress: Boolean): SttChoice {
        val asBefore = if (ownAddress) SttChoice.Own else SttChoice.Default
        if (feature == false) return asBefore
        return when (stored) { null -> asBefore; SttChoice.Own -> asBefore; else -> stored }
    }

    fun label(c: SttChoice): String = when (c) { SttChoice.Default -> DEFAULT; SttChoice.Own -> OWN; is SttChoice.Model -> c.label }

    /** The mic works: an own address is set, or the server lists its speech models. */
    fun available(feature: Boolean, ownAddress: Boolean) = feature || ownAddress

    /**
     * The stored model is no longer one that can be used. A provider that could not be asked proves nothing about its models.
     */
    fun gone(stored: SttChoice?, list: SttModelList): Boolean {
        val m = stored as? SttChoice.Model ?: return false
        val now = list.models.firstOrNull { it.id == m.id } ?: return list.unreachable.isEmpty() || (m.provider.isNotEmpty() && m.provider !in list.unreachable)
        return !now.live
    }
    fun goneLine(m: SttChoice.Model) = "${m.label} is gone. Dictation uses the server default."

    fun search(models: List<SttModel>, q: String): List<SttModel> =
        q.trim().lowercase().let { t -> if (t.isEmpty()) models else models.filter { t in it.label.lowercase() || t in it.id.lowercase() || t in it.provider.lowercase() } }

    /** In the server's order, one group per provider. */
    fun groups(models: List<SttModel>): List<Pair<String, List<SttModel>>> = models.groupBy { it.provider }.toList()

    /**
     * The state of a dictation in a few words. [choosing]: the server takes a model; one that does not keeps the single word it
     * always had.
     */
    fun status(phase: DictPhase, stopping: Boolean, choosing: Boolean): String = when {
        !choosing -> "Listening"
        stopping -> WORKING
        phase == DictPhase.Connecting -> "Connecting, keep talking"
        phase == DictPhase.AfterStop -> "Listening, words come after you stop"
        else -> "Listening"
    }

    /** A plain sentence for every error of a dictation. The server's own is used when it sent one. */
    fun errorLine(code: String?, message: String?): String = message?.trim()?.takeIf { it.isNotEmpty() } ?: when (code) {
        "model_unavailable" -> "That speech model isn't answering. Try again or choose another."
        "model_dropped" -> "The speech model stopped answering. What it heard so far is kept."
        "unknown_model" -> "That speech model is gone. Choose another."
        "model_not_live" -> "That speech model can't write while you talk. Choose a live one."
        "bad_request" -> "The server couldn't start dictation. Try again."
        else -> "Couldn't transcribe"
    }
}

/** Opens the socket the choice asks for. A chosen model the server no longer takes is replaced by the default, with all the audio so far. */
class ChosenSttConnector(
    private val choice: suspend () -> SttChoice,
    /** The server takes a model; false = everything as before. */
    private val choosing: () -> Boolean,
    private val own: suspend () -> SttLink,
    private val live: suspend (model: String?) -> SttLink,
    private val onGone: suspend (SttChoice.Model) -> Unit,
) : SttConnector {
    override suspend fun open(): SttLink = when (val c = choice()) {
        SttChoice.Default -> live(null)
        SttChoice.Own -> own().let { l -> if (choosing()) AfterStopLink(l) else l }
        is SttChoice.Model -> ModelLink(live(c.id), { live(null) }) { onGone(c) }
    }
}

/** Says first that the words come only after the person stops. */
private class AfterStopLink(private val link: SttLink) : SttLink by link {
    override val events: Flow<SttEvent> = flow { emit(SttEvent.Phase(DictPhase.AfterStop)); link.events.collect { emit(it) } }
}

/** A dictation with a chosen model: the audio is kept until the model is ready, so nothing said meanwhile is lost if it turns out to be gone. */
private class ModelLink(private val first: SttLink, private val reopen: suspend () -> SttLink, private val onGone: suspend () -> Unit) : SttLink {
    private val lock = Any()
    private var cur = first
    private var held: java.io.ByteArrayOutputStream? = java.io.ByteArrayOutputStream()
    private var stopped = false
    private var closed = false

    override val events: Flow<SttEvent> = flow {
        emit(SttEvent.Phase(DictPhase.Connecting))
        var gone = false
        first.events.transformWhile { e ->
            if (e is SttEvent.Error && e.code in GONE) { gone = true; false }
            else {
                // The model took the audio: from here on it is the server that keeps it.
                if (e is SttEvent.Phase || e is SttEvent.Partial || e is SttEvent.Final) synchronized(lock) { held = null }
                emit(e); true
            }
        }.collect { emit(it) }
        if (!gone) return@flow
        first.close()
        onGone()
        val next = try { reopen() } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            emit(SttEvent.Error("Can't reach the speech service", false)); emit(SttEvent.Closed); return@flow
        }
        synchronized(lock) {
            cur = next
            held?.toByteArray()?.let { all -> var at = 0; while (at < all.size) { val n = minOf(CHUNK, all.size - at); next.audio(all.copyOfRange(at, at + n), n); at += n } }
            held = null
            if (stopped) next.stop()
            if (closed) next.close()
        }
        emit(SttEvent.Phase(DictPhase.Live))
        next.events.collect { emit(it) }
    }
    override fun audio(pcm: ByteArray, len: Int) { synchronized(lock) { held?.write(pcm, 0, len); cur.audio(pcm, len) } }
    override fun stop() { synchronized(lock) { stopped = true; cur.stop() } }
    override fun close() { synchronized(lock) { closed = true; cur.close() } }

    private companion object { val GONE = setOf("unknown_model", "model_not_live"); const val CHUNK = 3200 }
}

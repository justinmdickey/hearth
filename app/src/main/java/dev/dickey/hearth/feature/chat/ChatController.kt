package dev.dickey.hearth.feature.chat

import dev.dickey.hearth.data.SessionsRepository
import dev.dickey.hearth.data.THINKING
import dev.dickey.hearth.data.TranscriptCache
import dev.dickey.hearth.model.ApprovalCard
import dev.dickey.hearth.model.ApprovalStatus
import dev.dickey.hearth.model.ImageData
import dev.dickey.hearth.net.Frame
import dev.dickey.hearth.net.LinkClosedException
import dev.dickey.hearth.net.PiHostClient
import dev.dickey.hearth.net.ProtocolException
import dev.dickey.hearth.net.arr
import dev.dickey.hearth.net.bool
import dev.dickey.hearth.net.dbl
import dev.dickey.hearth.net.long
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.str
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class ChatState(
    val transcript: Transcript = Transcript(),
    /** Earlier conversations (after /new), oldest first. Read-only, shown above the New line. */
    val history: List<Transcript> = emptyList(),
    /** One title per entry of [history] when it came from the profile timeline (shown collapsed as "Earlier: <title>"); empty for the old local history. */
    val historyTitles: List<String> = emptyList(),
    /** Cursor for older topics of the profile, or null when there are no more. */
    val moreEarlier: String? = null,
    /** Key of the first item that arrived while the user was away; the divider goes above it. */
    val awayKey: String? = null,
    val attached: Boolean = false,
    val error: String? = null,
    /** Attach failed for a reason other than being offline. */
    val failed: Boolean = false,
    /** Approval cards: pending ones first asked, then how each ended. Newest last. */
    val approvals: List<ApprovalCard> = emptyList(),
    /** When this conversation was created (epoch ms), for the "New" line before its first message. */
    val freshAt: Long? = null,
    /** Where a Live session sat in the transcript (item index) and how long it lasted: drawn as one "Live · N min" line. */
    val liveMarks: List<LiveMark> = emptyList(),
    /** Context window use (null until the server has said). */
    val usage: ContextUsage? = null,
    /** The model this conversation uses now (from the stats), with its display name. */
    val model: dev.dickey.hearth.model.ModelRef? = null, val modelName: String? = null,
    /** A compaction is running (epoch ms it started), else null. */
    val compactingSince: Long? = null,
    /** Speed of the last finished run, shown under its final reply. Null until a run finishes. */
    val lastRun: LastRun? = null,
    /** 1.15: the chat's thinking level as the stats last said (or as just set), null when unknown. */
    val thinkingLevel: String? = null,
    /** 1.15: the latest Claude plan-limit state from the stats; null on Hearth's own engine or before any was seen. */
    val rateLimit: dev.dickey.hearth.model.RateLimitInfo? = null,
) {
    val waiting get() = approvals.any { it.status == ApprovalStatus.Pending }
}

/** How full the context window is. Any part can be unknown (the model has no known window). [percent] is 0–100. */
data class ContextUsage(
    val tokens: Long?, val maxTokens: Long?, val percent: Double?,
    /** What fills the context, in the server's fixed order (system, tools, summary, messages, toolResults, images). Empty when unknown. */
    val breakdown: List<Pair<String, Long>> = emptyList(),
    /** Percent at which the server compacts by itself (the profile setting; 80 until a profile says otherwise). */
    val autoCompactPct: Int = 80,
    /** When the conversation was last compacted (epoch ms), if known. */
    val compactedAt: Long? = null,
) {
    val known get() = percent != null
}

data class LiveMark(val index: Int, val minutes: Int)

/** Output speed of one finished run: tokens per second, output tokens, and how long it took. */
data class LastRun(val tokPerSec: Int, val tokens: Long, val seconds: Int)

/** One open conversation: cached transcript first, then attach{since}, then live events. */
class ChatController(
    val sessionId: String,
    private val client: PiHostClient,
    private val sessions: SessionsRepository,
    private val cache: TranscriptCache,
    private val scope: CoroutineScope,
    /** The profile timeline: topics before the given conversation (or cursor), oldest first. Null = not available, use the local history. */
    private val earlier: (suspend (before: String) -> dev.dickey.hearth.model.TimelinePage?)? = null,
    /** The percent the profile compacts at (read each time the numbers are fetched). */
    private val autocompact: () -> Int = { 80 },
    /** The engine of the profile this chat is in (durable or claude-code), read when it matters; null = unknown. Before [restAnswer], which callers pass as a trailing lambda. */
    private val engine: () -> String? = { null },
    /** Answer over REST when the socket can't (it dropped). Throws on failure. */
    private val restAnswer: suspend (id: String, allow: Boolean) -> Unit = { _, _ -> throw LinkClosedException() },
) {
    /** What the user chose, by approval id, so a `pending_ui` that drops the card reads as Allowed/Denied and not Expired. */
    private val chosen = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val _state = MutableStateFlow(ChatState())
    val state: StateFlow<ChatState> = _state.asStateFlow()
    private var entries = ArrayList<JsonObject>()
    private var local = 0
    private var thinkingSet = false
    /** True once get_session_stats answered: from then on the stats' model (or the profile's engine) says which engine runs this chat. */
    private var statsSeen = false
    /** Bumped by every [setThinking]: a stats answer to a request sent before the latest change must not undo it. */
    private val thinkSeq = java.util.concurrent.atomic.AtomicLong()
    private var lastCompacted: Long? = null
    private var runStartedAt: Long? = null
    private var lastOutputTokens: Long? = null
    private var jobs = mutableListOf<Job>()

    fun start() {
        entries = ArrayList(cache.load(sessionId))
        if (entries.isNotEmpty()) _state.update { it.copy(transcript = TranscriptReducer.fromEntries(entries)) }
        sessions.open.value = sessionId
        sessions.info(sessionId)?.created?.let { c -> runCatching { java.time.Instant.parse(c).toEpochMilli() }.getOrNull() }?.let { t -> _state.update { it.copy(freshAt = t) } }
        scope.launch {
            val page = earlier?.invoke(sessionId)
            if (page != null) applyEarlier(page, replace = true)
            else {
                val old = sessions.archived().filter { it != sessionId }.mapNotNull { id -> TranscriptReducer.fromEntries(cache.load(id)).takeIf { it.items.isNotEmpty() } }
                if (old.isNotEmpty()) _state.update { it.copy(history = old) }
            }
        }
        jobs += client.frames.onEach { onFrame(it) }.launchIn(scope)
        jobs += client.connected.onEach { attach() }.launchIn(scope)
        if (client.isConnected) scope.launch { attach() }
    }

    private fun applyEarlier(page: dev.dickey.hearth.model.TimelinePage, replace: Boolean) {
        val topics = page.topics.filter { it.sessionId != sessionId && !it.gone }
        val ts = topics.map { TranscriptReducer.fromEntries(it.entries) }
        val titles = topics.mapIndexed { i, t -> t.title?.takeIf { it.isNotBlank() } ?: (ts[i].items.firstOrNull { it is UserItem } as? UserItem)?.text?.take(60)?.takeIf { it.isNotBlank() } ?: "Earlier" }
        _state.update { s -> if (replace) s.copy(history = ts, historyTitles = titles, moreEarlier = page.nextBefore) else s.copy(history = ts + s.history, historyTitles = titles + s.historyTitles, moreEarlier = page.nextBefore) }
    }

    /** Older topics of the profile, added above the ones already shown. */
    fun loadMoreEarlier() {
        val before = _state.value.moreEarlier ?: return
        scope.launch { earlier?.invoke(before)?.let { applyEarlier(it, replace = false) } }
    }

    fun stop() {
        jobs.forEach { it.cancel() }; jobs.clear()
        if (sessions.open.value == sessionId) sessions.open.value = null
        cache.save(sessionId, entries.takeLast(600))
        // Skip the detach if the chat was reopened meanwhile: a late detach would drop the new controller's subscription.
        if (client.isConnected && !sessions.isRunning(sessionId)) scope.launch { if (sessions.open.value != sessionId) runCatching { client.request("sessions.detach", sessionId) } }
    }

    suspend fun attach() {
        try {
            val since = _state.value.transcript.lastEntryId
            val data = client.request("sessions.attach", sessionId) { if (since != null) put("since", since) }
            val delta = data.arr("entries")?.mapNotNull { it as? JsonObject } ?: emptyList()
            val replaced = data.bool("replacedHistory") == true
            val running = data.str("status").let { it == "streaming" || it == "needs_input" }
            val before = _state.value.transcript
            if (replaced) entries.clear()
            entries.addAll(delta)
            var t = if (replaced) Transcript() else before
            delta.forEach { t = TranscriptReducer.applyEntry(t, it) }
            t = if (running) t.copy(running = true) else t.settled()
            // Everything that arrived in this delta, while the chat was closed, is "while you were away".
            val oldKeys = before.items.map { it.key }.toSet()
            val away = if (!replaced && before.items.isNotEmpty()) t.items.firstOrNull { it.key !in oldKeys && it !is UserItem }?.key else null
            _state.update { it.copy(transcript = t, awayKey = away ?: it.awayKey, attached = true, error = null, failed = false) }
            syncApprovals(data.arr("pendingUi"))
            persist()
            scope.launch { refreshUsage() }
        } catch (e: LinkClosedException) {
            _state.update { it.copy(attached = false) }
        } catch (e: ProtocolException) {
            _state.update { it.copy(attached = false, failed = true, error = e.message) }
        }
    }

    private fun onFrame(f: Frame) {
        if (f.sessionId != sessionId) return
        when (f.type) {
            "pi.event" -> {
                val ev = f.raw.obj("event") ?: return
                if (ev.str("type") == "entry_appended") ev.obj("entry")?.let { entries.add(it) }
                _state.update { it.copy(transcript = TranscriptReducer.applyEvent(it.transcript, ev)) }
                when (ev.str("type")) {
                    "agent_settled" -> { persist(); scope.launch { refreshUsage() } }
                    "compaction_start" -> _state.update { it.copy(compactingSince = System.currentTimeMillis(), transcript = it.transcript.copy(running = true)) }
                    "compaction_end" -> {
                        lastCompacted = System.currentTimeMillis()
                        _state.update { it.copy(compactingSince = null, error = ev.str("errorMessage")?.takeIf { m -> m.isNotBlank() } ?: it.error) }
                        scope.launch { refreshUsage() }
                    }
                }
            }
            "sessions.status" -> {
                val st = f.raw.str("status")
                if (st == "idle" || st == "error") _state.update { it.copy(transcript = it.transcript.settled()) }
                else if (st == "streaming") _state.update { it.copy(transcript = it.transcript.copy(running = true)) }
            }
            "pi.ui_request" -> f.raw.obj("request")?.let { addApproval(it) }
            "pending_ui" -> syncApprovals(f.raw.arr("pending"))
            "error" -> _state.update { it.copy(error = f.raw.obj("error")?.str("message")) }
        }
    }

    private fun cardOf(r: JsonObject): ApprovalCard? {
        if (r.str("method") != "confirm") return null
        val id = r.str("id") ?: return null
        val title = r.str("title").orEmpty()
        val summary = title.removePrefix("Hearth wants to:").removePrefix("Hearth wants to").trim().ifBlank { title.ifBlank { "do something" } }
        return ApprovalCard(id, summary, r.str("message").orEmpty())
    }

    private fun addApproval(r: JsonObject) {
        val card = cardOf(r) ?: return
        _state.update { s -> if (s.approvals.any { it.id == card.id }) s else s.copy(approvals = s.approvals + card.copy(after = s.transcript.items.lastOrNull()?.key)) }
    }

    /** [pending] is the full current set. A card that is no longer in it ended: our answer, or else expired (denied, not run). */
    private fun syncApprovals(pending: JsonArray?) {
        val live = pending?.mapNotNull { (it as? JsonObject)?.let(::cardOf) } ?: emptyList()
        _state.update { s ->
            val known = s.approvals.map { old ->
                if (old.status != ApprovalStatus.Pending || live.any { it.id == old.id }) old
                else old.copy(status = when (chosen[old.id]) { true -> ApprovalStatus.Allowed; false -> ApprovalStatus.Denied; null -> ApprovalStatus.Expired })
            }
            s.copy(approvals = known + live.filter { n -> known.none { it.id == n.id } }.map { it.copy(after = s.transcript.items.lastOrNull()?.key) })
        }
    }

    /** Allow or Deny a card. The card settles when the server says it is gone (or at once if the server says it already is). */
    suspend fun answerApproval(id: String, allow: Boolean) {
        if (_state.value.approvals.firstOrNull { it.id == id }?.status != ApprovalStatus.Pending) return
        chosen[id] = allow
        try {
            try {
                withAttach { client.request("pi.ui_response", sessionId) { put("response", buildJsonObject { put("type", "extension_ui_response"); put("id", id); put("confirmed", allow) }) } }
            } catch (e: LinkClosedException) { restAnswer(id, allow) }
            settle(id, if (allow) ApprovalStatus.Allowed else ApprovalStatus.Denied)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            chosen.remove(id)
            val gone = (e as? ProtocolException)?.code == "not_found" || (e as? dev.dickey.hearth.net.BrainException)?.status == 404
            if (gone) settle(id, ApprovalStatus.Expired)
            else _state.update { it.copy(error = if (e is LinkClosedException || e is dev.dickey.hearth.net.BrainException && e.status == 0) "Offline, try again" else e.message) }
        }
    }

    private fun settle(id: String, status: ApprovalStatus) =
        _state.update { s -> s.copy(approvals = s.approvals.map { if (it.id == id && it.status == ApprovalStatus.Pending) it.copy(status = status) else it }) }

    /** Ask for the context numbers. Quiet on failure: the ring just stays as it was (or grey). */
    /** The model was switched: show it at once, then read the numbers again (the window follows the model). */
    fun modelChanged(ref: dev.dickey.hearth.model.ModelRef, name: String?) { _state.update { it.copy(model = ref, modelName = name) }; scope.launch { refreshUsage() } }

    suspend fun refreshUsage() {
        try {
            val seq = thinkSeq.get()
            val data = withAttach { client.request("pi.command", sessionId) { put("command", buildJsonObject { put("id", "stats-${System.nanoTime()}"); put("type", "get_session_stats") }) } }
            data.obj("response")?.obj("data")?.obj("model")?.let { m -> m.str("modelId")?.let { id -> _state.update { it.copy(model = dev.dickey.hearth.model.ModelRef(m.str("provider").orEmpty(), id), modelName = m.str("name")) } } }
            val stats = data.obj("response")?.obj("data")
            if (stats != null) {
                statsSeen = true
                // A level read before the latest /effort is stale: keep the one just set.
                _state.update { it.copy(rateLimit = dev.dickey.hearth.model.ClaudeParse.rateLimit(stats.obj("rateLimit")), thinkingLevel = stats.str("thinkingLevel")?.takeIf { thinkSeq.get() == seq } ?: it.thinkingLevel) }
            }
            val output = stats?.obj("tokens")?.long("output")
            val started = runStartedAt
            if (output != null) {
                val prev = lastOutputTokens
                if (started != null && prev != null && output > prev) {
                    val elapsed = (System.currentTimeMillis() - started) / 1000.0
                    if (elapsed >= 1.0) {
                        val made = output - prev
                        _state.update { it.copy(lastRun = LastRun((made / elapsed).toInt().coerceAtLeast(1), made, elapsed.toInt().coerceAtLeast(1))) }
                    }
                }
                // Always keep the baseline, even with no run in progress (attach, model switch):
                // without it the first run after opening a chat has nothing to compare against.
                lastOutputTokens = output
                if (started != null) runStartedAt = null
            }
            val u = stats?.obj("contextUsage") ?: return
            val bd = u.arr("breakdown")?.mapNotNull { (it as? JsonObject)?.let { o -> (o.str("kind") ?: return@let null) to (o.long("tokens") ?: 0L) } } ?: emptyList()
            val at = _state.value.transcript.items.filterIsInstance<CompactItem>().lastOrNull()?.at ?: lastCompacted
            _state.update { it.copy(usage = ContextUsage(u.long("tokens"), u.long("maxTokens") ?: u.long("contextWindow"), u.dbl("percent"), bd, autoCompactPct = autocompact(), compactedAt = at)) }
        } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e }
    }

    fun persist() { cache.save(sessionId, entries.takeLast(600)) }

    /** Send a prompt. While a run is live it is steered into it (the server queues it). */
    suspend fun send(text: String, images: List<ImageData> = emptyList()): Boolean {
        // Hearth's own engine always runs at THINKING; a Claude Code chat keeps the effort it has (auto unless /effort or the profile says).
        // Which engine runs the chat is read from the stats first; when it still isn't known, nothing is forced (and it is asked again next time).
        if (!thinkingSet) {
            if (!statsSeen) refreshUsage()
            when (durable()) {
                true -> runCatching {
                    withAttach { client.request("pi.command", sessionId) { put("command", buildJsonObject { put("id", "think-${System.nanoTime()}"); put("type", "set_thinking_level"); put("level", THINKING) }) } }
                    thinkingSet = true
                }
                false -> thinkingSet = true
                null -> {}
            }
        }
        runStartedAt = System.currentTimeMillis()
        val busy = _state.value.transcript.running
        val n = ++local
        _state.update { it.copy(transcript = it.transcript.withLocalUser(n, text, images), error = null) }
        return try {
            withAttach { sendPrompt(n, text, images, busy) }
            _state.update { it.copy(transcript = it.transcript.copy(running = true)) }
            true
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            _state.update { s -> s.copy(transcript = s.transcript.copy(items = s.transcript.items.filterNot { it.key == "u:local:$n" }), error = if (e is LinkClosedException) "Offline" else e.message) }
            false
        }
    }

    private suspend fun sendPrompt(n: Int, text: String, images: List<ImageData>, busy: Boolean) {
        run {
            client.request("pi.command", sessionId) {
                put("command", buildJsonObject {
                    put("id", "p$n-${System.nanoTime()}")
                    put("type", "prompt")
                    put("message", text)
                    if (busy) put("streamingBehavior", "steer")
                    if (images.isNotEmpty()) put("images", buildJsonArray {
                        images.forEach { add(buildJsonObject { put("type", "image"); put("data", it.base64); put("mimeType", it.mimeType) }) }
                    })
                })
            }
        }
    }

    suspend fun stopRun() { runCatching { withAttach { client.request("pi.command", sessionId) { put("command", buildJsonObject { put("id", "abort-${System.nanoTime()}"); put("type", "abort") }) } } } }

    /** Drop everything the person sent while a run was busy (the engine's clear_queue). Returns the cleared text so the composer can take it back; the queue_update that follows empties the list. */
    suspend fun clearQueue(): String = runCatching {
        val data = withAttach { client.request("pi.command", sessionId) { put("command", buildJsonObject { put("id", "clearq-${System.nanoTime()}"); put("type", "clear_queue") }) } }.obj("data")
        (data?.arr("steering").orEmpty() + data?.arr("followUp").orEmpty()).mapNotNull { (it as? JsonPrimitive)?.content }.filter { it.isNotBlank() }.joinToString("\n\n")
    }.getOrDefault("")

    /**
     * Safety net for every request on this session: if the server says this connection is not attached
     * (code not_attached, "sessions.attach first": after a reconnect, or the daemon dropped the subscription),
     * attach and run it once more.
     */
    private suspend fun <T> withAttach(block: suspend () -> T): T = try { block() } catch (e: ProtocolException) {
        if (e.code != "not_attached" && !e.message.orEmpty().contains("attach first", ignoreCase = true)) throw e
        attach(); block()
    }

    /** True when this chat runs on Claude Code: its stats name the claude-code provider, or (before any stats) its profile's engine is Claude Code. */
    fun claude(): Boolean = durable() == false

    /** True for a confirmed Hearth (durable) chat, false for Claude Code, null while neither the stats' model nor the profile's engine says. */
    fun durable(): Boolean? = ChatEngine.durable(_state.value.model?.provider, engine())

    /** /effort: set the thinking level (pi set_thinking_level). Null on success, else one line. Hearth's own default is then left alone. */
    suspend fun setThinking(level: String): String? = try {
        val data = withAttach { client.request("pi.command", sessionId) { put("command", buildJsonObject { put("id", "think-${System.nanoTime()}"); put("type", "set_thinking_level"); put("level", level) }) } }
        val resp = data.obj("response")
        if (resp?.bool("success") == false) (resp.str("error") ?: "Couldn't change the effort")
        else { thinkSeq.incrementAndGet(); thinkingSet = true; _state.update { it.copy(thinkingLevel = level) }; null }
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        if (e is LinkClosedException) "Offline" else (e.message ?: "Couldn't change the effort")
    }

    /** /compact [instructions]: ask the server to compact, with what to keep when given. Returns null on success, else one line for the composer. */
    suspend fun compact(instructions: String? = null): String? = try {
        val data = withAttach { client.request("pi.command", sessionId, timeoutMs = ChatEngine.compactTimeoutMs(claude())) { put("command", buildJsonObject {
            put("id", "compact-${System.nanoTime()}"); put("type", "compact"); instructions?.trim()?.takeIf { it.isNotEmpty() }?.let { put("customInstructions", it) }
        }) } }
        val resp = data.obj("response")
        if (resp?.bool("success") == false) (resp.str("error") ?: "Couldn't compact")
        // Claude Code compacts by running its own /compact and refuses when there is nothing yet; its answer need not carry the summary.
        else if (resp?.obj("data")?.str("summary").isNullOrEmpty() && !claude()) "Nothing to compact yet" else null
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        if (e is LinkClosedException) "Offline" else (e.message ?: "Couldn't compact")
    }

    /** The last assistant text, for notifications and voice replies. */
    fun lastAssistantText(): String? = (_state.value.transcript.items.lastOrNull { it is AssistantItem && it.text.isNotBlank() } as? AssistantItem)?.text

    /** A Live session ended: the turns since [index] are in the transcript as ordinary messages; put one line above them. */
    fun markLive(index: Int, minutes: Int) { _state.update { s -> if (s.transcript.items.size > index) s.copy(liveMarks = (s.liveMarks + LiveMark(index, minutes)).distinctBy { it.index }) else s } }

    fun dismissError() = _state.update { it.copy(error = null) }
}

/** 1.15: which engine runs a chat, and what that changes. Pure, for tests. */
object ChatEngine {
    /** From the stats' model provider when known, else the profile's engine; null when neither is known. */
    fun durable(statsProvider: String?, profileEngine: String?): Boolean? = when {
        !statsProvider.isNullOrEmpty() -> statsProvider != dev.dickey.hearth.data.ProfileEngines.CLAUDE
        profileEngine != null -> profileEngine != dev.dickey.hearth.data.ProfileEngines.CLAUDE
        else -> null
    }

    /** Claude Code compacts by running a whole turn and can take minutes; Hearth's own engine keeps its two. */
    fun compactTimeoutMs(claude: Boolean): Long = if (claude) 300_000L else 120_000L
}

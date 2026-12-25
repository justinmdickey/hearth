package dev.dickey.hearth.feature.chat

import dev.dickey.hearth.data.SessionsRepository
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
import kotlinx.coroutines.sync.withLock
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
    /** The full model id that answered in this chat (claude-opus-5-6), when the server says. Cleared when the model is switched. */
    val modelRan: String? = null,
    /** A compaction is running (epoch ms it started), else null. */
    val compactingSince: Long? = null,
    /** Speed of the last finished run, shown under its final reply. Null until a run finishes. */
    val lastRun: LastRun? = null,
    /** 1.15: the chat's thinking level as the stats last said (or as just set), null when unknown. */
    val thinkingLevel: String? = null,
    /** 1.15: the latest Claude plan-limit state from the stats; null on Hearth's own engine or before any was seen. */
    val rateLimit: dev.dickey.hearth.model.RateLimitInfo? = null,
    /** When the copy on this phone was last saved (epoch ms); null when there is none. Shown while the chat is not attached. */
    val savedAt: Long? = null,
    /** The server's code for a failed attach ("not_found" = the chat is gone), else null. */
    val errorCode: String? = null,
    /** When the live run began (epoch ms), as well as this phone knows: the one timer counts from here, across reconnects. */
    val runSince: Long? = null,
    /** What the server last said the run is doing (Claude Code's `run_status`); null when it has not said. */
    val runStatus: RunStatus? = null,
    /** Whether the oldest messages are here too: a long chat opens with the newest ones (see [ChatController.loadOlder]). */
    val older: FindLogic.Older = FindLogic.Older.Done,
) {
    /** True while the transcript on screen is only the saved copy: nothing in it is known to be current. */
    val stale get() = !attached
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
    /** The server lets a Claude Code chat answer with another provider's model: then [engine] says what runs this chat, not the model. */
    private val ownModels: () -> Boolean = { false },
    /** The copies on the phone's disk of what this chat sent and the server has not answered for. Null: nothing is kept (tests of other things). */
    val sends: ChatSends? = null,
    /** Lets a connector's tool run without a question from now on, in this chat's profile. Throws on failure. Null: this chat cannot. */
    private val always: (suspend (dev.dickey.hearth.model.ConnectorAsk) -> Unit)? = null,
    /** Send a kept message that goes over REST again, under its id. Null: this chat cannot. */
    private val restAgain: (suspend (id: String) -> dev.dickey.hearth.data.ReplyResult)? = null,
    /** Answer over REST when the socket can't (it dropped). Throws on failure. */
    private val restAnswer: suspend (id: String, allow: Boolean) -> Unit = { _, _ -> throw LinkClosedException() },
) {
    /** How long a send waits for the server's answer (tests shorten it). */
    internal var sendTimeoutMs: Long = 20_000

    /** What the user chose, by approval id, so a `pending_ui` that drops the card reads as Allowed/Denied and not Expired. */
    private val chosen = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val _state = MutableStateFlow(ChatState())
    val state: StateFlow<ChatState> = _state.asStateFlow()
    private var entries = ArrayList<JsonObject>()
    /** Guards [entries]: frames, an attach and a save (which may come from the main thread) all touch it. */
    private val entriesLock = Any()
    private val saveLock = Any()
    /** One attach at a time, so the second asks only for what the first did not bring. */
    private val attachLock = kotlinx.coroutines.sync.Mutex()
    /** Frames and the attach answer change the transcript one after the other, never interleaved. */
    private val gate = kotlinx.coroutines.sync.Mutex()
    /** While an attach waits for its answer, this chat's frames wait here: the server sends them after the answer, so they are applied after it. */
    private var held: ArrayList<Frame>? = null
    private var local = 0
    /** True once get_session_stats answered: from then on the stats' model (or the profile's engine) says which engine runs this chat. */
    private var statsSeen = false
    /** Bumped by every [setThinking]: a stats answer to a request sent before the latest change must not undo it. */
    private val thinkSeq = java.util.concurrent.atomic.AtomicLong()
    private var lastCompacted: Long? = null
    private var runStartedAt: Long? = null
    private var lastOutputTokens: Long? = null
    private var jobs = mutableListOf<Job>()
    /** Entries that arrived since the copy on disk was last written, and when that was. */
    private var unsaved = 0
    private var savedClock = System.currentTimeMillis()
    /** Stop was tapped: the settle that follows is a stop, whether or not the server writes that down. */
    @Volatile private var stopAsked = false
    /** Texts whose send got no answer in time. One that turns up in the transcript after all was sent. */
    private val unanswered = java.util.concurrent.CopyOnWriteArrayList<String>()
    /** Prompts of this chat on the wire with no answer yet: a message sent now joins the run they start. */
    private val outgoing = java.util.concurrent.atomic.AtomicInteger()
    /** "Not sent" rows a Retry is working on right now (by the id of the kept copy, or the row's number). */
    private val retrying: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** [start] told the ledger a screen serves this chat. */
    private var opened = false
    private val _keptSettled = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    /** A kept message was settled (taken after all, or now shown as not sent): a screen that still lists it lets go. */
    val keptSettled: kotlinx.coroutines.flow.SharedFlow<Unit> = _keptSettled
    private val _lateSent = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 8)
    /** A message whose send timed out arrived after all: the composer can let go of its copy. */
    val lateSent: kotlinx.coroutines.flow.SharedFlow<String> = _lateSent

    fun start() {
        prime()
        sends?.let { s -> s.ledger.opened(s.chat); opened = true; jobs += s.ledger.changes.onEach { showKept() }.launchIn(scope) }
        if (!holding) { holding = true; sessions.hold(sessionId) }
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
        // A new connection knows nothing of this chat yet: it is a copy until the attach answers.
        // Listening before this returns: a connection that completes right now is not missed (then nobody would attach, and the chat would never appear).
        jobs += scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { client.connected.collect { _state.update { it.copy(attached = false) }; attach(); sendKept() } }
        // The connection went: what is on screen is a copy from now on, until the next attach.
        jobs += client.state.onEach { _ -> _state.update { if (client.isConnected || !it.attached) it else it.copy(attached = false) } }.launchIn(scope)
        if (client.isConnected) scope.launch { attach(); sendKept() }
    }

    /** This chat holds its session: from [start] to [stop]. */
    private var holding = false

    /** The saved copy, without listening to anything: [start] begins with it, and a chat nobody has open is settled from it unseen. */
    fun prime() {
        entries = ArrayList(cache.load(sessionId))
        // A saved copy is shown as it was left: whether its last run went on is not known until the server says.
        if (entries.isNotEmpty()) _state.update { it.copy(transcript = TranscriptReducer.fromEntries(entries, settle = false), savedAt = cache.savedAt(sessionId),
            // The copy keeps the newest entries only: one that is full may have lost its beginning.
            older = if (entries.size >= KEPT) FindLogic.Older.Failed else FindLogic.Older.Done) }
        showKept()
    }

    /**
     * On the phone's disk before the box is emptied: from here until the server answers, the message cannot be lost. One that
     * was back in the box or in the offline queue is on its way again.
     */
    fun keep(id: String, text: String, images: List<ImageData> = emptyList()): Boolean {
        val s = sends ?: return true
        // Counted as on its way before it is on disk: nobody else may take it for a message that waits to be sent.
        s.ledger.fly(id)
        val kept = s.keep(id, text, images)
        if (kept != Kept.Yes) s.ledger.landed(id)
        return kept != Kept.Failed
    }
    /** [keep] for a message with pictures: megabytes are written, so not on the main thread. The caller waits for it before the box empties. */
    suspend fun keepOff(id: String, text: String, images: List<ImageData>): Boolean = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { keep(id, text, images) }

    /**
     * The "Not sent" rows that stand for kept messages, brought in line with the disk: one in doubt, one that was on its way
     * when the app died (until the next attach settles it), and one written for another address of this chat. A row whose
     * copy is gone (sent after all, by whoever) goes too.
     *
     * One at a time, looking and changing together: it is called from the ledger's changes and from every send, on any thread.
     * A look from before a send had ended, written after that send had put its "Not sent" row there, took the row away again:
     * the message was on the disk and nowhere on the screen.
     */
    private fun showKept(): Unit = synchronized(keptLock) {
        val s = sends ?: return
        val want = (s.mine().filter { (it.state == KeptSend.UNSENT || it.state == KeptSend.FLIGHT) && !s.ledger.isFlying(it.id) } + s.foreign()).sortedBy { it.seq }
        val ids = want.map { it.id }.toSet()
        val have = _state.value.transcript.unsent
        if (want.isEmpty() && have.none { it.kept != null }) return
        val fresh = want.filter { e -> have.none { it.kept == e.id } }.map { WaitingSend(++local, it.text, emptyList(), kept = it.id) to it.pics }
        _state.update { st ->
            val keep = st.transcript.unsent.filter { it.kept == null || it.kept in ids }
            val add = fresh.map { it.first }.filter { r -> keep.none { it.kept == r.kept } }
            if (add.isEmpty() && keep.size == st.transcript.unsent.size) st else st.copy(transcript = st.transcript.copy(unsent = keep + add))
        }
        // Pictures come from the disk when the row is there, never on this thread.
        fresh.filter { it.second > 0 }.forEach { (row, _) -> scope.launch { s.ledger.images(row.kept!!)?.let { imgs -> _state.update { st -> st.copy(transcript = st.transcript.copy(unsent = st.transcript.unsent.map { if (it.kept == row.kept) it.copy(images = imgs) else it })) } } } }
    }

    private val keptLock = Any()

    private fun dropRow(kept: String) = _state.update { st -> if (st.transcript.unsent.none { it.kept == kept }) st else st.copy(transcript = st.transcript.copy(unsent = st.transcript.unsent.filterNot { it.kept == kept })) }

    /** The person's stored messages after entry [after] (all of them for null), or null when that entry is not in the conversation any more. */
    private fun userTextsAfter(after: String?): List<String>? = synchronized(entriesLock) {
        val i = if (after == null) -1 else entries.indexOfFirst { it.str("id") == after }
        if (after != null && i < 0) null else entries.drop(i + 1).mapNotNull { TranscriptReducer.userText(it) }
    }

    /**
     * Kept messages that went out and got no answer: did the server take them after all? The conversation says ([SendCheck]).
     * Taken: the copy goes. Not taken: it may go again under its id. Not knowable: it shows as not sent and the person decides
     * (one that is back in the box stays there). With [sureOnly], after one stored message arrived, only a certain yes counts.
     */
    private fun settleKept(sureOnly: Boolean = false, also: String? = null) {
        val s = sends ?: return
        // One whose request is on the wire right now is answered by that request ([also]: the one a send asks about before it goes again).
        val tried = s.mine().filter { it.tried && it.state != KeptSend.UNSENT && (it.id == also || !s.ledger.isFlying(it.id)) }
        if (tried.isEmpty()) return
        // One that went out in another session (the chat changed engine since) cannot be looked up here.
        val verdicts = SendCheck.verdicts(tried.filter { it.session == sessionId }, ::userTextsAfter, _state.value.transcript.queued)
        var changed = false
        for (e in tried) when (verdicts[e.id] ?: SendCheck.Verdict.Unknown) {
            SendCheck.Verdict.Taken -> { s.ledger.remove(e.id); dropRow(e.id); if (e.state == KeptSend.BOX) _lateSent.tryEmit(e.text); changed = true }
            SendCheck.Verdict.NotTaken -> if (!sureOnly) s.ledger.update(e.id) { it.copy(tried = false, after = null, ahead = 0) }
            SendCheck.Verdict.Unknown -> if (!sureOnly && e.state != KeptSend.BOX) { s.ledger.update(e.id) { it.copy(state = KeptSend.UNSENT) }; changed = true }
        }
        if (changed) { showKept(); _keptSettled.tryEmit(Unit) }
    }

    /**
     * After an attach: kept messages the server does not have go again, oldest first, under the ids they always had. With
     * [queue] the ones typed offline go too (no screen is open to send them). Returns how many went.
     */
    suspend fun sendKept(queue: Boolean = false): Int { val s = sends ?: return 0; return s.ledger.lock(s.chat).withLock { sendKeptLocked(queue).went } }

    /** How [sendKeptLocked] ended: [clear] when nothing that should go before the offline queue is still waiting. */
    class KeptRun(val went: Int, val clear: Boolean)

    /**
     * [sendKept] for a caller that holds the chat's lock. [go] is asked before each message: the hub stops when a screen has
     * opened the chat meanwhile. A message typed more than [KeptSend.MAX_AGE_MS] ago does not go by itself: it shows as not sent.
     */
    internal suspend fun sendKeptLocked(queue: Boolean, go: () -> Boolean = { true }): KeptRun {
        val s = sends ?: return KeptRun(0, true)
        if (!_state.value.attached) return KeptRun(0, false)
        var went = 0
        try {
            for (e in s.mine()) {
                if (!go()) return KeptRun(went, false)
                val now = s.get(e.id) ?: continue
                if (s.ledger.isFlying(now.id)) continue
                val waits = now.state == KeptSend.QUEUE
                if (now.state != KeptSend.FLIGHT && !(queue && waits)) continue
                // One that went out and is not settled yet waits for the next attach to say.
                if (now.tried) return KeptRun(went, false)
                if (s.ledger.tooOld(now)) { s.ledger.update(now.id) { it.copy(state = KeptSend.UNSENT) }; continue }
                // Half a message is not sent: pictures that cannot be read leave it to the person.
                val images = s.ledger.images(now.id)
                if (images == null) { s.ledger.update(now.id) { it.copy(state = KeptSend.UNSENT) }; continue }
                if (!go()) return KeptRun(went, false)
                // No screen holds it. Refused: it shows as not sent. No answer: it is asked about after the next attach. One from the queue stays in the queue.
                if (!send(now.text, images, now.id, home = if (waits) KeptSend.QUEUE else null)) return KeptRun(went, false)
                went++
            }
            return KeptRun(went, true)
        } finally { showKept() }
    }

    /** A waiting message that is too old to go by itself: it leaves the queue and shows as not sent. True when that happened. */
    fun expire(id: String): Boolean {
        val s = sends ?: return false
        val e = s.get(id) ?: return false
        if (e.state == KeptSend.UNSENT) return true
        // One that went out already is asked about first, whatever its age: marked not sent here, a Retry would send it blind.
        if (e.state != KeptSend.QUEUE || e.tried || s.ledger.isFlying(id) || !s.ledger.tooOld(e)) return false
        s.ledger.update(id) { it.copy(state = KeptSend.UNSENT) }
        showKept()
        return true
    }

    /**
     * Before the offline queue goes: the conversation is current and the messages that were already on their way are settled
     * (sent again, or shown as not sent). False when that could not be done, and the queue waits. The caller holds the chat's lock.
     */
    internal suspend fun settleFirst(): Boolean {
        if (sends == null) return true
        if (!_state.value.attached) { attachLock.withLock { }; if (!_state.value.attached && !attach()) return false }
        return sendKeptLocked(queue = false).clear
    }

    /** The person lets go of a message shown as not sent. What comes back is Undo, or null when nothing was removed. */
    suspend fun removeUnsent(n: Int): (suspend () -> Unit)? {
        val w = _state.value.transcript.unsent.firstOrNull { it.n == n } ?: return null
        // A Retry has this row: the message is going out, and it is too late to take it back.
        val claim = w.kept ?: "n:$n"
        if (!retrying.add(claim)) return null
        try {
            val ledger = sends?.ledger
            val copy = w.kept?.let { ledger?.get(it) }
            // Its pictures go from the disk with it, so Undo holds them.
            val images = copy?.let { ledger?.images(it.id) } ?: w.images
            w.kept?.let { ledger?.remove(it) }
            _state.update { it.copy(transcript = it.transcript.copy(unsent = it.transcript.unsent.filterNot { u -> u.n == n })) }
            return {
                if (copy != null && ledger != null) {
                    // Under its own id and in its own place, but it never goes out by itself: the person looks at it, and Retry sends it.
                    val back = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { ledger.put(copy.copy(images = images, pics = 0, state = KeptSend.UNSENT)) }
                    if (back == null) _state.update { it.copy(error = SAVE_FAILED) }
                    showKept()
                } else _state.update { st -> if (st.transcript.unsent.any { it.n == n }) st else st.copy(transcript = st.transcript.copy(unsent = st.transcript.unsent + w)) }
            }
        } finally { retrying.remove(claim) }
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
        if (opened) { opened = false; sends?.let { it.ledger.closed(it.chat) } }
        if (holding) { holding = false; sessions.release(sessionId) }
        // Opened again already (the new one started before this one ended): it is on screen, and it keeps the session.
        if (sessions.open.value == sessionId && !sessions.isHeld(sessionId)) sessions.open.value = null
        persist()
        // Skip the detach if the chat was reopened meanwhile: a late detach would drop the new controller's subscription.
        if (client.isConnected && !sessions.isRunning(sessionId)) scope.launch { runCatching { client.detachUnless(sessionId) { sessions.isHeld(sessionId) } } }
    }

    suspend fun attach(): Boolean = attachLock.withLock {
        gate.withLock { if (held == null) held = ArrayList() }
        try {
            val since = _state.value.transcript.lastEntryId
            val data = client.request("sessions.attach", sessionId) { if (since != null) put("since", since) }
            gate.withLock {
                applyAttach(data)
                // What the server sent after its answer comes after it here too, whichever thread saw it first.
                held?.also { held = null }?.forEach { handle(it) }
                // The conversation is current: it says what became of messages that went out without an answer.
                settleKept()
            }
            persist()
            scope.launch { refreshUsage() }
            true
        } catch (e: LinkClosedException) {
            _state.update { it.copy(attached = false) }
            false
        } catch (e: ProtocolException) {
            _state.update { it.copy(attached = false, failed = true, error = e.message, errorCode = e.code) }
            false
        } finally {
            // No answer (offline, refused, cancelled): nothing that waited is thrown away.
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { gate.withLock { held?.also { held = null }?.forEach { handle(it) } } }
        }
    }

    private fun applyAttach(data: JsonObject) {
        val delta = data.arr("entries")?.mapNotNull { it as? JsonObject } ?: emptyList()
        val replaced = data.bool("replacedHistory") == true
        val running = data.str("status").let { it == "streaming" || it == "needs_input" }
        val before = _state.value.transcript
        synchronized(entriesLock) { if (replaced) entries.clear(); entries.addAll(delta) }
        var t = if (replaced) Transcript() else before
        delta.forEach { t = TranscriptReducer.applyEntry(t, it) }
        // A message whose send got no answer may be among what was missed: it was sent.
        delta.forEach { e -> TranscriptReducer.userText(e)?.let { text -> if (unanswered.remove(text)) _lateSent.tryEmit(text) } }
        // What the server holds in its queue right now (a chat opened in the middle of a run shows it at once).
        data.obj("queue")?.let { q -> t = t.copy(queued = (q.arr("steering").orEmpty() + q.arr("followUp").orEmpty()).mapNotNull { (it as? JsonPrimitive)?.content }) }
        t = lostInClear(t, delta)
        // Joining a live run: text that is streaming now started before this attach.
        t = if (running) t.copy(running = true, joinedLate = true) else t.settled()
        val since0 = if (running) (_state.value.runSince ?: RunClock.fromItems(t.items) ?: System.currentTimeMillis()) else null
        // Everything that arrived in this delta, while the chat was closed, is "while you were away".
        val oldKeys = before.items.map { it.key }.toSet()
        val away = if (!replaced && before.items.isNotEmpty()) t.items.firstOrNull { it.key !in oldKeys && it !is UserItem }?.key else null
        _state.update { it.copy(transcript = t, older = if (replaced) FindLogic.Older.Done else it.older, awayKey = away ?: it.awayKey, attached = true, error = null, failed = false, errorCode = null, runSince = since0, runStatus = if (running) it.runStatus else null) }
        if (!running) stopAsked = false
        syncApprovals(data.arr("pendingUi"))
    }

    /** The messages before the ones this phone kept, read once and put above them. Nothing on screen changes its place for it. */
    fun loadOlder() {
        // Here already, or on its way.
        if (_state.value.older != FindLogic.Older.Failed) return
        _state.update { it.copy(older = FindLogic.Older.Searching) }
        scope.launch {
            var ok = false
            try {
                val data = withAttach { client.request("pi.command", sessionId) { put("command", buildJsonObject { put("id", "entries-${System.nanoTime()}"); put("type", "get_entries") }) } }
                val all = data.obj("response")?.obj("data")?.arr("entries")?.mapNotNull { it as? JsonObject }
                val first = synchronized(entriesLock) { entries.firstOrNull()?.str("id") }
                val n = if (all == null || first == null) -1 else all.indexOfFirst { it.str("id") == first }
                if (n >= 0) {
                    val before = all!!.take(n)
                    val old = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { TranscriptReducer.fromEntries(before, settle = false) }
                    gate.withLock {
                        // The history was replaced meanwhile: then all of it came.
                        if (synchronized(entriesLock) { entries.firstOrNull()?.str("id") } != first) { ok = _state.value.older == FindLogic.Older.Done; return@withLock }
                        val kept = synchronized(entriesLock) { ArrayList(entries) }
                        val st = _state.value
                        val whole = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { WholeChat.join(old, kept, st.transcript) }
                        synchronized(entriesLock) { entries.addAll(0, before) }
                        _state.update { now ->
                            // What the person did meanwhile (sent, stopped) is in the transcript of now.
                            val t = if (now.transcript === st.transcript) whole else WholeChat.join(old, kept, now.transcript)
                            now.copy(transcript = t, liveMarks = WholeChat.marks(now.liveMarks, now.transcript.items, t.items))
                        }
                        ok = true
                    }
                }
            } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e } finally { _state.update { it.copy(older = if (ok) FindLogic.Older.Done else FindLogic.Older.Failed) } }
        }
    }

    private suspend fun onFrame(f: Frame) {
        if (f.sessionId != sessionId) return
        gate.withLock { held?.let { it.add(f); return } ; handle(f) }
    }

    private fun handle(f: Frame) {
        when (f.type) {
            "pi.event" -> {
                val ev = f.raw.obj("event") ?: return
                if (ev.str("type") == "entry_appended") ev.obj("entry")?.let { e ->
                    synchronized(entriesLock) { entries.add(e) }; unsaved++
                    TranscriptReducer.userText(e)?.let { text -> if (unanswered.remove(text)) _lateSent.tryEmit(text); settleKept(sureOnly = true) }
                }
                _state.update { it.copy(transcript = TranscriptReducer.applyEvent(it.transcript, ev)) }
                // Not only when the run ends: a long run that is cut off must leave a recent copy behind.
                if (unsaved >= SAVE_EVERY || (unsaved > 0 && System.currentTimeMillis() - savedClock >= SAVE_AFTER_MS)) persist()
                when (ev.str("type")) {
                    "agent_start" -> _state.update { it.copy(runSince = it.runSince ?: System.currentTimeMillis(), runStatus = null) }
                    "run_status" -> RunStatus.parse(ev).let { rs -> _state.update { it.copy(runStatus = rs, runSince = rs.elapsedMs?.let { ms -> System.currentTimeMillis() - ms } ?: it.runSince) } }
                    "agent_settled" -> { ended(); persist(); scope.launch { refreshUsage() } }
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
                if (st == "idle" || st == "error") { _state.update { it.copy(transcript = it.transcript.settled()) }; ended() }
                else if (st == "streaming") _state.update { it.copy(transcript = it.transcript.copy(running = true), runSince = it.runSince ?: System.currentTimeMillis()) }
            }
            "pi.ui_request" -> f.raw.obj("request")?.let { addApproval(it) }
            "pending_ui" -> syncApprovals(f.raw.arr("pending"))
            "error" -> _state.update { it.copy(error = f.raw.obj("error")?.str("message")) }
        }
    }

    /** The run is over: the timer and the status line go, and a stop the person asked for is written down if the server did not. */
    private fun ended() {
        val stopped = stopAsked
        stopAsked = false
        _state.update { s ->
            val items = s.transcript.items
            val turn = items.subList(items.indexOfLast { it is UserItem || it is CompactItem } + 1, items.size)
            val mark = stopped && turn.none { it is AssistantItem && it.stopMark }
            s.copy(runSince = null, runStatus = null, transcript = if (mark) s.transcript.withItem(AssistantItem("a:local:stop:${++local}", "", stop = "aborted")) else s.transcript)
        }
    }

    private fun cardOf(r: JsonObject): ApprovalCard? = ApprovalText.card(r)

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

    /** "Always allow" for a connector's tool: the server is told first, then the question is answered. True when the server took the first; when it refused, nothing is answered. */
    suspend fun alwaysAllow(id: String): Boolean {
        val card = _state.value.approvals.firstOrNull { it.id == id } ?: return false
        val ask = card.connector ?: return false
        val tell = always ?: return false
        if (card.status != ApprovalStatus.Pending || card.busy || !ApprovalText.mayAlways(card) || !telling.add(id)) return false
        busy(id, true)
        try { tell(ask) } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            _state.update { it.copy(error = dev.dickey.hearth.feature.profiles.ConnectorLogic.failed("Not always allowed, and not answered", (e as? dev.dickey.hearth.net.ProjectsException)?.offline == true, e.message)) }
            return false
        } finally { busy(id, false); telling.remove(id) }
        answerApproval(id, true)
        return true
    }
    private val telling = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private fun busy(id: String, on: Boolean) = _state.update { s -> s.copy(approvals = s.approvals.map { if (it.id == id) it.copy(busy = on) else it }) }

    /** Allow or Deny a card. The card settles when the server says it is gone (or at once if the server says it already is). */
    suspend fun answerApproval(id: String, allow: Boolean) {
        val card = _state.value.approvals.firstOrNull { it.id == id }
        if (card == null || card.status != ApprovalStatus.Pending || card.busy) return
        if (allow && card.truncated) return   // text that is not whole can only be denied, whoever asks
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
    fun modelChanged(ref: dev.dickey.hearth.model.ModelRef, name: String?) { _state.update { it.copy(model = ref, modelName = name, modelRan = null) }; scope.launch { refreshUsage() } }

    suspend fun refreshUsage() {
        try {
            val seq = thinkSeq.get()
            val data = withAttach { client.request("pi.command", sessionId) { put("command", buildJsonObject { put("id", "stats-${System.nanoTime()}"); put("type", "get_session_stats") }) } }
            data.obj("response")?.obj("data")?.obj("model")?.let { m -> m.str("modelId")?.let { id -> _state.update { it.copy(model = dev.dickey.hearth.model.ModelRef(m.str("provider").orEmpty(), id), modelName = m.str("name"), modelRan = m.str("resolvedModel")?.takeIf { r -> r.length <= 80 }) } } }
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

    /** Write the copy this phone keeps. Called when a run ends, when the chat closes, and every so often while entries arrive. */
    fun persist() {
        unsaved = 0; savedClock = System.currentTimeMillis()
        // One after the other, each with what is there when its turn comes: an older copy never lands on a newer one.
        val copy = synchronized(saveLock) { synchronized(entriesLock) { entries.takeLast(KEPT) }.also { cache.save(sessionId, it) } }
        if (copy.isNotEmpty()) _state.update { it.copy(savedAt = savedClock) }
    }

    /** Send a prompt. While a run is live it is steered into it (the server queues it). */
    /**
     * [id] is the message's command id. The server runs an id once and answers a repeat as done without running it, so a caller
     * that sends the same message again because it was never taken passes the id it used before; a new message gets a new one.
     */
    suspend fun send(text: String, images: List<ImageData> = emptyList(), id: String = SendIds.newId(), home: String? = KeptSend.BOX, auto: Boolean = false, onFail: (() -> Unit)? = null): Boolean =
        try { sendOnce(text, images, id, home, auto, onFail) } finally { sends?.let { it.ledger.landed(id); showKept() } }

    /** [home]: where the kept copy is when the send fails: back in the box, back in the offline queue, or (null) with no box to go to, as a row in the chat. */
    private suspend fun sendOnce(text: String, images: List<ImageData>, id: String, home: String?, auto: Boolean, onFail: (() -> Unit)?): Boolean {
        val s = sends
        if (s == null) {
            // The same text again after a send that got no answer in time: the server may have taken the first one.
            // Ask what it has before sending a second copy (the catch-up clears the text from [unanswered] when it is there).
            if (images.isEmpty() && text in unanswered) {
                attach()
                if (text !in unanswered) return true
                if (_state.value.transcript.queued.any { it.trim() == text.trim() }) { unanswered.remove(text); _lateSent.tryEmit(text); return true }
            }
        } else {
            // Where the conversation ends and whether a run is live must be known first: an attach in progress is waited for.
            if (!_state.value.attached && client.isConnected) { attachLock.withLock { }; if (!_state.value.attached) attach() }
            val was = s.get(id)
            // Settled under this id already (answered, or found in the conversation): the server has it.
            if (was == null && s.ledger.hasLeft(id)) return true
            if (was?.tried == true) {
                // It went out before and nobody answered. Ask the conversation before it goes a second time.
                if (attach()) settleKept(also = id)
                val now = s.get(id)
                // Taken after all, or not knowable: then it shows as not sent (the row appears when this returns), and the person decides.
                if (now == null || now.state == KeptSend.UNSENT) return true
                // Still not known (the conversation could not be asked): it does not go blind. It is back where it came from, and the next attach says.
                if (now.tried) {
                    if (!client.isConnected) _state.update { it.copy(error = "Offline") }
                    onFail?.invoke()
                    s.ledger.update(id) { it.copy(state = if (it.state != KeptSend.FLIGHT) it.state else home ?: KeptSend.FLIGHT) }
                    return false
                }
            }
            // Nobody tapped Send for this one now ([auto]: the offline queue going out): too old, and it shows as not sent instead.
            if (auto) s.get(id)?.takeIf { s.ledger.tooOld(it) }?.let { s.ledger.update(id) { it.copy(state = KeptSend.UNSENT) }; return true }
        }
        // The thinking level is the profile's (or what /effort set for this chat): nothing is forced here.
        runStartedAt = System.currentTimeMillis()
        // A message sent before the first one is answered joins the run the first one starts, like any message sent during a run.
        val busy = _state.value.transcript.running || outgoing.get() > 0
        val n = ++local
        if (s != null) {
            val t = _state.value.transcript
            fun same(o: String) = o.trim() == text.trim()
            // The same words already on their way from here will be stored after this point too: that many must not be taken for this message later.
            val ahead = t.items.count { it is UserItem && it.key.startsWith("u:local:") && same(it.text) } + t.waiting.count { same(it.text) } +
                s.mine().count { it.id != id && it.tried && it.state != KeptSend.UNSENT && !s.ledger.isFlying(it.id) && same(it.text) }
            s.goingOut(id, text, images, sessionId, t.lastEntryId, ahead)
            s.ledger.fly(id)
            dropRow(id)
        }
        // While a run is busy the message waits in the queue row, once; otherwise it is echoed in place at once.
        _state.update { it.copy(transcript = if (busy) it.transcript.withWaiting(n, text, images) else it.transcript.withLocalUser(n, text, images), error = null, runSince = if (busy) it.runSince else runStartedAt) }
        outgoing.incrementAndGet()
        return try {
            withAttach { sendPrompt(id, text, images, busy) }
            _state.update { it.copy(transcript = it.transcript.copy(running = true), runSince = it.runSince ?: runStartedAt) }
            // The server has answered for it: the copy on disk goes.
            s?.ledger?.remove(id)
            true
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            // No answer in time is not a refusal: the server may have it. If it turns up, [lateSent] says so.
            val unknown = e is LinkClosedException || (e as? ProtocolException)?.code == "timeout"
            if (s == null && (e as? ProtocolException)?.code == "timeout") { unanswered.add(text); if (unanswered.size > 8) unanswered.removeAt(0) }
            _state.update { st -> st.copy(transcript = st.transcript.withoutWaiting(n).let { t -> t.copy(items = t.items.filterNot { it.key == "u:local:$n" }) }, error = if (e is LinkClosedException) "Offline" else e.message, runSince = if (st.transcript.running) st.runSince else null) }
            // The caller puts it back where the person sees it (the box) before the copy stops counting as on its way.
            onFail?.invoke()
            // Refused: the server does not have it. No answer: it may. Either way nothing sends it again by itself from here, unless it waits in the offline queue.
            // One write, with the state it ends in. No box to go back to: one that may have arrived stays "on its way" (the next attach says), one that was refused shows as not sent.
            s?.ledger?.update(id) { it.copy(state = if (it.state != KeptSend.FLIGHT) it.state else home ?: if (unknown && it.tried) KeptSend.FLIGHT else KeptSend.UNSENT, tried = unknown && it.tried, after = if (unknown) it.after else null, ahead = if (unknown) it.ahead else 0) }
            false
        } finally { outgoing.decrementAndGet() }
    }

    private suspend fun sendPrompt(id: String, text: String, images: List<ImageData>, busy: Boolean) {
        run {
            client.request("pi.command", sessionId, timeoutMs = sendTimeoutMs) {
                put("command", buildJsonObject {
                    put("id", id)
                    put("type", "prompt")
                    put("message", text)
                    if (busy) put("streamingBehavior", "steer")
                    val files = images.mapNotNull { it.file }
                    if (files.isNotEmpty()) put("attachments", buildJsonArray { files.forEach { add(JsonPrimitive(it.id)) } })
                    if (images.any { it.file == null }) put("images", buildJsonArray {
                        images.filter { it.file == null }.forEach { add(buildJsonObject { put("type", "image"); put("data", it.base64); put("mimeType", it.mimeType) }) }
                    })
                })
            }
        }
    }

    /**
     * Stop the run. Messages sent from here that still wait are not lost and never drawn as sent before they are: the server sends
     * them on as the next turn and says so (`queueKept` in its answer); an older server dropped them, and they then show "Not sent" with Retry.
     */
    suspend fun stopRun() {
        stopAsked = true
        val mine = _state.value.transcript.waiting.map { it.n }.toSet()
        // Until the server has answered, a settle must not turn them into ordinary sent messages.
        if (mine.isNotEmpty()) _state.update { it.copy(transcript = it.transcript.copy(held = true)) }
        val answer = runCatching { withAttach { client.request("pi.command", sessionId) { put("command", buildJsonObject { put("id", "abort-${System.nanoTime()}"); put("type", "abort") }) } } }
        if (mine.isEmpty()) return
        val reply = answer.getOrNull()
        val kept = (reply?.obj("response")?.obj("data") ?: reply?.obj("data"))?.long("queueKept")
        // Answered, but nothing about the queue: a server from before this, which emptied it. Refused: the same, for what has not arrived.
        val dropped = if (reply != null) kept == null || reply.obj("response")?.bool("success") == false
            else (answer.exceptionOrNull() as? ProtocolException)?.let { it.code != "timeout" } == true
        _state.update { s ->
            val t = s.transcript.copy(held = false)
            s.copy(transcript = when {
                dropped -> t.copy(waiting = t.waiting.filterNot { it.n in mine }, unsent = t.unsent + t.waiting.filter { it.n in mine })
                // The server sends them on: they stay in the queue row until their entries arrive.
                kept != null -> t
                // No answer (offline, too slow): not known. As before, a run that has ended shows them as sent echoes until the entries say otherwise.
                else -> if (t.running) t else t.settled()
            })
        }
    }

    /**
     * Retry on a message a Stop left unsent: it is sent as a new message, with its pictures, under a new id. The server took
     * it once and then dropped it, so its old id would be answered as done and nothing would run.
     */
    suspend fun resendUnsent(n: Int): Boolean {
        val w = _state.value.transcript.unsent.firstOrNull { it.n == n } ?: return false
        // One Retry per row at a time: a second tap while the first is still at work sends nothing (and a Remove waits its turn).
        val claim = w.kept ?: "n:$n"
        if (!retrying.add(claim)) return false
        try { return resendClaimed(w, n) } finally { retrying.remove(claim) }
    }

    private suspend fun resendClaimed(w: WaitingSend, n: Int): Boolean {
        val s = sends
        if (w.kept == null || s == null) {
            _state.update { it.copy(transcript = it.transcript.copy(unsent = it.transcript.unsent.filterNot { u -> u.n == n })) }
            val ok = send(w.text, w.images, SendIds.newId())
            if (!ok) _state.update { it.copy(transcript = it.transcript.copy(unsent = it.transcript.unsent + w)) }
            return ok
        }
        var copy = s.ledger.get(w.kept)
        // The copy is gone: it was sent after all while this row stood here. Nothing goes again.
        if (copy == null) { dropRow(w.kept); return true }
        // Typed in a notification: its id counts over REST, so there the same message can go again and never twice.
        if (copy.rest && copy.server == s.serverNow() && restAgain != null) return when (val r = restAgain.invoke(copy.id)) {
            is dev.dickey.hearth.data.ReplyResult.NotSent -> { _state.update { it.copy(error = r.message) }; false }
            dev.dickey.hearth.data.ReplyResult.Busy -> false
            dev.dickey.hearth.data.ReplyResult.Sent -> { dropRow(copy.id); true }
        }
        if (copy.server == s.serverNow() && copy.state == KeptSend.FLIGHT) {
            // It was on its way and the server has not been asked yet: ask, so that nothing goes twice.
            if (!attach()) return false
            sendKept()
            copy = s.ledger.get(w.kept)
            if (copy == null) { dropRow(w.kept); return true }
            if (copy.state == KeptSend.FLIGHT) return false
        }
        // Nobody can know whether the server took it, and the person says send: a new message, kept before the old copy goes.
        val images = s.ledger.images(w.kept) ?: emptyList()
        val id = SendIds.newId()
        if (!keepOff(id, copy.text, images)) { _state.update { it.copy(error = SAVE_FAILED) }; return false }
        s.ledger.remove(w.kept)
        // If this one gets no answer either, it stays "on its way" and the next attach settles it: a second Retry never sends blind.
        return send(copy.text, images, id, home = null)
    }

    /**
     * Take back everything the person sent while a run was busy (the engine's clear_queue), for the message box. A server with
     * `features.queueMessages` gives whole messages back, with their pictures and files. An older one gives text: then it is what the
     * server hands back plus what was sent from here and it had not listed yet, and pictures and files come from this phone's own rows.
     * Null = no answer; the messages stay where they are, see [clearing].
     */
    suspend fun clearQueue(): Cleared? {
        val before = _state.value.transcript
        clearing = before.waiting
        val answer = try { withAttach { client.request("pi.command", sessionId) { put("command", buildJsonObject { put("id", "clearq-${System.nanoTime()}"); put("type", "clear_queue") }) } } }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            // Refused: nothing was taken back. Too slow: the next attach tells, so ask for it now.
            catch (e: ProtocolException) { if (e.code == "timeout") scope.launch { attach() } else clearing = emptyList(); return null }
            catch (_: Exception) { return null }
        clearing = emptyList()
        // The cleared queue is the command's data; older servers put it at the top of the answer.
        val data = answer.obj("response")?.obj("data") ?: answer.obj("data")
        _state.update { it.copy(transcript = it.transcript.copy(waiting = emptyList())) }
        data?.arr("messages")?.let { return Cleared.of(it) }
        val server = (data?.arr("steering").orEmpty() + data?.arr("followUp").orEmpty()).mapNotNull { (it as? JsonPrimitive)?.content }.filter { it.isNotBlank() }
        // The server said nothing back (an older one): what the queue row showed is what was cleared.
        val texts = if (server.isNotEmpty()) server + before.copy(queued = server).queueTexts().drop(server.size) else before.queueTexts()
        val left = before.waiting.toMutableList()
        val mine = texts.map { t -> left.firstOrNull { it.isThis(t) }?.also { left.remove(it) } }
        return Cleared.of(texts.mapIndexed { i, t -> Cleared(mine[i]?.text ?: t, mine[i]?.images.orEmpty()) })
    }

    /**
     * What waited when the person asked for it back and no answer came. The server may have taken it out of its queue, and it says
     * so only once. The next attach tells: what is neither in the queue nor in the chat shows as "Not sent", with Retry.
     */
    @Volatile private var clearing: List<WaitingSend> = emptyList()

    private fun lostInClear(t: Transcript, delta: List<JsonObject>): Transcript {
        val asked = clearing; if (asked.isEmpty()) return t
        clearing = emptyList()
        val said = (t.queued + delta.mapNotNull(TranscriptReducer::userText)).toMutableList()
        val lost = asked.filter { w -> val i = said.indexOfFirst(w::isThis); if (i >= 0) { said.removeAt(i); false } else true }
        return t.copy(waiting = t.waiting.filterNot { w -> lost.any { it.n == w.n } }, unsent = t.unsent + lost.filter { l -> t.unsent.none { it.n == l.n } })
    }

    /**
     * Safety net for every request on this session: if the server says this connection is not attached
     * (code not_attached, "sessions.attach first": after a reconnect, or the daemon dropped the subscription),
     * attach and run it once more.
     */
    private suspend fun <T> withAttach(block: suspend () -> T): T = try { block() } catch (e: ProtocolException) {
        if (e.code != "not_attached" && !e.message.orEmpty().contains("attach first", ignoreCase = true)) throw e
        attach(); block()
    }

    /** True when this chat runs on Claude Code: see [ChatEngine.durable]. */
    fun claude(): Boolean = durable() == false

    /** True for a confirmed Hearth (durable) chat, false for Claude Code, null while neither the stats' model nor the profile's engine says. */
    fun durable(): Boolean? = ChatEngine.durable(_state.value.model?.provider, engine(), ownModels())

    /** /effort: set the thinking level (pi set_thinking_level). Null on success, else one line. Hearth's own default is then left alone. */
    suspend fun setThinking(level: String): String? = try {
        val data = withAttach { client.request("pi.command", sessionId) { put("command", buildJsonObject { put("id", "think-${System.nanoTime()}"); put("type", "set_thinking_level"); put("level", level) }) } }
        val resp = data.obj("response")
        if (resp?.bool("success") == false) (resp.str("error") ?: "Couldn't change the effort")
        else { thinkSeq.incrementAndGet(); _state.update { it.copy(thinkingLevel = level) }; null }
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
    /**
     * From the stats' model provider when known, else [engine] (the chat's, or its profile's); null when neither is known.
     * With [ownModels] any provider can answer in a Claude Code chat: only a Claude model still says it all, else [engine] goes first.
     */
    fun durable(statsProvider: String?, engine: String?, ownModels: Boolean = false): Boolean? = when {
        ownModels && engine != null && statsProvider != dev.dickey.hearth.data.ProfileEngines.CLAUDE -> engine != dev.dickey.hearth.data.ProfileEngines.CLAUDE
        !statsProvider.isNullOrEmpty() -> statsProvider != dev.dickey.hearth.data.ProfileEngines.CLAUDE
        engine != null -> engine != dev.dickey.hearth.data.ProfileEngines.CLAUDE
        else -> null
    }

    /** Claude Code compacts by running a whole turn and can take minutes; Hearth's own engine keeps its two. */
    fun compactTimeoutMs(claude: Boolean): Long = if (claude) 300_000L else 120_000L
}

/** What the server says a live run is doing: the tool that has run longest, and how much else is still going. */
data class RunStatus(val tool: String? = null, val subagents: Int = 0, val backgroundTasks: Int = 0, val elapsedMs: Long? = null) {
    /** "Running a command · 1 subagent", in plain words; null when there is nothing to add to the timer. */
    fun line(): String? = listOfNotNull(
        tool?.takeIf { it.isNotBlank() }?.let { n -> StepText.plain(StepItem("s", TranscriptReducer.kindOf(n.lowercase()), n.lowercase())) },
        if (subagents > 0) ChatLogic.plural(subagents, "subagent") else null,
        if (backgroundTasks > 0) ChatLogic.plural(backgroundTasks, "background task") else null,
    ).joinToString(" · ").ifEmpty { null }

    companion object {
        /** Every field is optional: an older or newer server may leave any of them out. */
        fun parse(ev: JsonObject): RunStatus = RunStatus(ev.obj("tool")?.str("name"), (ev.long("subagents") ?: 0L).toInt(), (ev.long("backgroundTasks") ?: 0L).toInt(), ev.long("elapsedMs")?.takeIf { it >= 0 })
    }
}

/** When did the live run start, if nobody said: the time of the last message the person sent. */
object RunClock {
    fun fromItems(items: List<ChatItem>): Long? =
        (items.lastOrNull { it is UserItem && !it.key.startsWith("u:local:") })?.key?.removePrefix("u:")?.toLongOrNull()?.takeIf { it > 1_000_000_000_000L }
}

/** How often the copy on the phone is written while a run goes on: after this many new entries, or this long. */
/** The phone could not write the message down: it stays where it is and nothing is sent on trust. */
const val SAVE_FAILED = "Couldn\u2019t save the message"
private const val SAVE_EVERY = 20
/** So many of the newest entries of a chat are kept on the phone. */
internal const val KEPT = 600
private const val SAVE_AFTER_MS = 30_000L

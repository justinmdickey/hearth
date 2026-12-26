package dev.dickey.hearth.feature.chat

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.data.VoiceConfig
import dev.dickey.hearth.feature.projects.ProjectLogic
import dev.dickey.hearth.feature.projects.ProjectPickChip
import dev.dickey.hearth.feature.projects.ProjectPickSheet
import dev.dickey.hearth.net.LinkState
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.Motion
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

class ChatViewModel(val container: AppContainer, val id: String, /** 1.29: the session the chat runs in now: [id] until it changes engine. */ val session: String = id) : androidx.lifecycle.ViewModel() {
    /** True for the empty new chat: no session exists yet; the first message creates it. */
    val draft = id.isEmpty()
    val controller = container.chat(session, id)
    /** 1.29: why the last model pick was refused, for the picker. */
    val pickError = MutableStateFlow<String?>(null)
    /** New chat: the profile chosen on its chips and a model picked before the first message. */
    val draftProfile = MutableStateFlow<String?>(null)
    private val picks = DraftPicks()
    val draftModel = picks.model
    /** 1.15: an effort picked with /effort before the first message; the chat is created with it, then it is forgotten. */
    val draftEffort = picks.effort
    /** 1.15: the sheet open over the chat (model, effort, context, a panel), or null. */
    val sheet = MutableStateFlow<ChatSheet?>(null)
    /** 1.15: the usage panel being shown. */
    val panel = MutableStateFlow<PanelUi?>(null)
    private val _composer = MutableStateFlow(ComposerState())
    /** The last send the server never took. Sent again unchanged it keeps its id, so a first copy that did arrive is not run twice. */
    private val failed = MutableStateFlow<FailedSend?>(null)
    val composer: StateFlow<ComposerState> = _composer.asStateFlow()
    val voice = VoiceModeController(controller, container.scope, container.recorder, container.sttOf { profile()?.id }, container.speech)
    val checks = dev.dickey.hearth.data.ChecksStore(container.brainApi, id, container.scope)
    /** Slider and stepper positions, table sort, the picked chart point: kept while the chat screen lives. */
    val replyState = androidx.compose.runtime.mutableStateMapOf<String, String>()
    val dictation = dev.dickey.hearth.voice.Dictation(container.scope, container.recorder, container.sttFor(id) { profile()?.id }, doneWaitMs = 60_000)
    @Volatile private var dictSession: Pair<String, String>? = null      // text before and after the cursor when listening began
    /** The person stopped; the last words are on their way and still show as they come. */
    @Volatile private var stopping = false
    /** One ending at a time: Send during it waits for the words instead of going without them. */
    private val finishing = kotlinx.coroutines.sync.Mutex()
    private val letGoLate: () -> Unit
    private val jobs = mutableListOf<Job>()

    init {
        if (!draft) {
            controller.start()
            jobs += container.scope.launch { checks.load() }
            // The first message of a new chat was typed before this session existed.
            // It was written down for this chat before the screen existed ([startChat]); it goes under that id.
            container.pendingFirst.remove(id)?.let { p ->
                val cid = p.id ?: SendIds.newId()
                jobs += container.scope.launch {
                    val back = { _composer.update { ComposerLogic.giveBack(it, p.text, p.images) } }
                    if (controller.keepOff(cid, p.text, p.images)) sendKeepingId(p.text, p.images, cid, back = back) else { back(); notice(SAVE_FAILED) }
                }
            }
        }
        // Listening before this returns, so a connection that completes right now is not missed.
        jobs += container.scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { container.client.connected.collect { if (!draft) checks.load(); _composer.value.files.filter { it.again }.forEach(::upload); flushOutbox(); loadCommands(); loadCan() } }
        // 1.15: the profile's slash commands; the last good list (or /new and /compact) until the server answers.
        _composer.update { it.copy(commands = container.commands.commandsFor(profile()?.id, chatId)) }
        // 1.29: the chat changed engine a moment ago; what was typed came along.
        if (!draft) container.composerCarry.remove(id)?.let { was -> _composer.update { it.copy(text = was.text, attachments = was.images, files = was.files) }; was.files.filter { it.going }.forEach(::upload) }
        // What the box held when the app was last alive: the typed text and the messages still waiting to go.
        // Offline queues an earlier build kept beside the typed text are in the store before this screen reads either place.
        container.moveQueues()
        container.composerDisk.load(id).let { kept ->
            val ledger = container.sendLedger
            val mine = controller.sends?.mine().orEmpty()
            // The offline queue is kept with the other sent messages now. One an earlier build wrote beside the typed text still comes back, once.
            val old = kept.outbox.indices.filter { i -> kept.ids.getOrNull(i).orEmpty().let { it.isBlank() || (!ledger.hasLeft(it) && ledger.get(it) == null) } }
            val queue = mine.filter { it.state == KeptSend.QUEUE }
            _composer.update { ComposerKeep.restore(it, kept.copy(outbox = old.map { i -> kept.outbox[i] } + queue.map { it.text }, ids = old.map { i -> kept.ids.getOrNull(i).orEmpty() } + queue.map { it.id })) }
            // A message that was on its way when the app died is settled by the chat itself; if the box had not been emptied on disk yet, it is not in the box too.
            val flight = mine.filter { it.state == KeptSend.FLIGHT }
            // (Its pictures are read from the disk off this thread, and its copy goes only once the box has them.)
            if (draft) flight.forEach { e ->
                if (e.pics == 0) { _composer.update { ComposerLogic.keptBack(it, e.text, emptyList()) }; ledger.remove(e.id) }
                else { jobs += container.scope.launch { val imgs = ledger.images(e.id).orEmpty(); _composer.update { ComposerLogic.keptBack(it, e.text, imgs) }; ledger.remove(e.id) } }
            }
            else flight.forEach { e -> _composer.update { ComposerLogic.afterKept(it, e.text) } }
            // Messages that came back into the box: the newest goes again under the id it had, with its pictures; one the box no longer holds is let go.
            val boxed = mine.filter { it.state == KeptSend.BOX }
            // (Pictures without words are in no saved text: the newest such message is the one the box held.)
            val pictures = boxed.lastOrNull { it.text.isBlank() && it.pics > 0 }
            val inBox = boxed.filter { e -> if (e.text.isBlank()) e.id == pictures?.id else _composer.value.text.contains(e.text) }
            val f = kept.failed?.let { (t, cid) -> FailedSend(t, emptyList(), cid) } ?: inBox.lastOrNull()?.let { FailedSend(it.text, emptyList(), it.id) }
            failed.value = f
            // Its pictures come back from the disk, off this thread.
            if (f != null && inBox.any { it.id == f.id && it.pics > 0 }) jobs += container.scope.launch {
                val imgs = ledger.images(f.id).orEmpty()
                if (imgs.isNotEmpty() && _composer.value.goes.isEmpty() && (f.text.isBlank() || _composer.value.text.trim() == f.text.trim())) { failed.update { it?.takeIf { x -> x.id == f.id }?.copy(images = imgs) ?: it }; _composer.update { if (it.goes.isEmpty()) ComposerLogic.with(it, imgs) else it } }
            }
            boxed.filter { e -> inBox.none { it.id == e.id } }.forEach { ledger.remove(it.id) }
        }
        letGoLate = container.lateWords.hold(id) { had, now -> _composer.update { it.copy(text = LateWords.settle(it.text, had, now)) } }
        jobs += container.scope.launch {
            kotlinx.coroutines.flow.combine(_composer.map { Triple(it.text, it.outbox, it.outboxIds) }.distinctUntilChanged(), failed) { c, f -> c to f }.collect { saveBox() }
        }
        // Already connected: nothing will announce a connection, so what waits here goes now (after what was on its way is settled).
        // The hub may have left this chat's queue to this screen a moment ago.
        if (container.client.isConnected) jobs += container.scope.launch { flushOutbox() }
        // A waiting message was settled without this screen (found in the conversation, or now shown as not sent): the queue lets go of it.
        jobs += container.scope.launch { container.sendLedger.changes.collect { _composer.update { pruned(it) } } }
        // Again when the chat's profile (or its engine) changes or becomes known: a chat the list didn't know yet, a profile switch.
        jobs += container.scope.launch {
            kotlinx.coroutines.flow.combine(container.profiles.state, container.chatIndex.chats) { _, _ -> profile()?.let { it.id to it.engine } }.distinctUntilChanged().collect { loadCommands() }
        }
        if (draft) jobs += container.scope.launch { container.profiles.state.map { it.current?.id }.distinctUntilChanged().collect { picks.profileIs(it); filesFor(it) } }
        jobs += container.scope.launch { dictation.ui.collect { onDictation(it) } }
        jobs += container.scope.launch { container.recordings.waiting.map { it[id] }.distinctUntilChanged().collect { w -> _composer.update { it.copy(recordings = w) } } }
        // A send that got no answer in time put its text back in the field. If the message arrived after all, the field lets go of it,
        // so it is not sent a second time.
        jobs += container.scope.launch { controller.lateSent.collect { t ->
            // It is in the conversation: the same words typed again later are a new message, not this one once more.
            failed.update { if (it != null && it.text.trim() == t.trim()) null else it }
            _composer.update { ComposerLogic.afterLateSend(it, t) }
        } }
    }

    /**
     * Write what the box holds now: the typed text (and the id of a message that came back into it) beside the chat, the
     * offline queue with the other kept messages. Always the state of this moment, so a late writer never puts back an older one.
     */
    @Synchronized private fun saveBox() {
        val c = _composer.value
        val f = failed.value?.takeIf { it.images.isEmpty() }?.let { it.text to it.id }
        val sends = controller.sends
        if (sends != null && container.serverAddress() != null) {
            // The phone could not write a waiting message down: it stays in the list, and the person is told.
            if (!sends.setQueue(c.outbox, c.outboxIds)) notice(SAVE_FAILED)
            container.composerDisk.save(id, c.text, emptyList(), emptyList(), f)
        }
        else container.composerDisk.save(id, c.text, c.outbox, c.outboxIds, f)
    }

    /** Without the waiting messages that already left the queue (sent by the hub while no screen was open, or settled after a restart). */
    private fun pruned(s: ComposerState): ComposerState = SendIds.settled(s).let { st -> st.outboxIds.filter { container.sendLedger.hasLeft(it) }.fold(st) { acc, gone -> SendIds.without(acc, gone) } }

    /** Try the chat again: reconnect when the link is down, else attach. */
    fun reconnect() {
        if (!container.client.isConnected) container.client.reconnectNow() else if (!draft) container.scope.launch { controller.attach() }
    }

    fun text(t: String) = _composer.update { it.copy(text = t, notice = null, quiet = null) }
    fun notice(line: String?) = _composer.update { it.copy(notice = line, quiet = null) }
    /** A shortcut on Home: its words are in the box, to change or to send. Never sent by themselves. */
    fun putPrompt(prompt: String) { _composer.update { it.copy(text = dev.dickey.hearth.feature.home.LayoutLogic.put(it.text, prompt), notice = null, quiet = null) }; write() }
    /** The message box, ready to type in. */
    fun write() = _composer.update { it.copy(writeSeq = it.writeSeq + 1) }
    /** One quiet line: a command did what was asked. */
    fun quiet(line: String) = _composer.update { it.copy(quiet = line, notice = null) }

    private suspend fun loadCommands() {
        val list = runCatching { container.commands.load(profile()?.id, chatId) }.getOrNull() ?: return
        _composer.update { it.copy(commands = list) }
    }
    fun addImage(r: Prepared) = _composer.update {
        when (r) { is Prepared.Ok -> it.copy(attachments = it.attachments + r.image, notice = null); is Prepared.Failed -> it.copy(notice = r.line) }
    }
    /** Issue #8: one picker pass with several photos. Selection order is kept; the soft cap drops the rest with a quiet notice. */
    fun addImages(batch: List<Prepared>) {
        if (batch.isEmpty()) return
        _composer.update { it ->
            val (images, notice) = ImageLogic.mergeBatch(it.attachments, batch)
            it.copy(attachments = images, notice = notice)
        }
    }
    // ---- files: copied, uploaded at once, named in the message when it is sent ----

    /** What works in this chat; null until the server has said, or on one that cannot say. */
    val can = MutableStateFlow<dev.dickey.hearth.model.ChatCan?>(null)
    suspend fun loadCan() {
        if (draft || container.projects.state.value.features.let { !it.attachments && !it.again && !it.sideQuestions }) return
        val p = profile()?.id ?: return
        runCatching { container.chatsApi.can(id, p) }.onSuccess { can.value = it; if (it.sideQuestions?.ok == true) side.load() }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
    }
    /** Changing one's own message, or trying it again. */
    val again = Again(container.scope, { profile()?.id }, container.chatsApi, id) { notice(it) }
    /** Questions about this chat that do not go into it. */
    val side = Side(container.scope, { profile()?.id }, container.chatsApi, id) { container.sessions.openChat(it) }
    init { if (!draft) jobs += container.scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { container.client.frames.collect(side::onFrame) } }
    /** Asked on the side: the words leave the box, if they still stand there. */
    fun askedAside(words: String) { if (_composer.value.text.trim() == words) text("") }
    private val uploading = java.util.concurrent.ConcurrentHashMap<String, Job>()
    private fun here(): String? = if (draft) container.profiles.state.value.active else profile()?.id

    /** Any files, from the picker or shared by another app. One that cannot come says why; the others still do. */
    fun addFiles(uris: List<android.net.Uri>, from: android.content.ContentResolver) {
        if (uris.isEmpty()) return
        container.scope.launch {
            // Shared right after the app started: what the server can do may not be known yet.
            if (!container.projects.state.value.features.attachments) kotlinx.coroutines.withTimeoutOrNull(10_000) { container.projects.state.first { it.loaded && !it.saved } }
            val f = container.projects.state.value.features
            if (!f.attachments) { notice(if (container.client.isConnected) dev.dickey.hearth.data.FileLogic.OLD_SERVER else "Can\u2019t send files while offline"); return@launch }
            can.value?.files?.takeIf { !it.ok }?.let { notice(it.reason ?: "Files can\u2019t be attached in this chat"); return@launch }
            var why: String? = null
            for (u in uris) {
                if (_composer.value.files.size >= f.filesPerMessage) { why = dev.dickey.hearth.data.FileLogic.tooMany(f.filesPerMessage); break }
                when (val t = container.uploads.take(from, u, f.fileMax)) {
                    is dev.dickey.hearth.data.Taken.No -> why = why ?: t.line
                    is dev.dickey.hearth.data.Taken.Ok -> t.file.copy(profile = here()).let { n -> _composer.update { it.copy(files = it.files + n, notice = null) }; upload(n) }
                }
            }
            why?.let { notice(it) }
        }
    }
    /** What another app shared: words under what is typed, pictures as photos, everything else as files. Nothing is sent. */
    fun addShared(s: dev.dickey.hearth.feature.share.Shared, ctx: android.content.Context) {
        if (s.text.isNotEmpty()) _composer.update { it.copy(text = dev.dickey.hearth.feature.share.ShareLogic.under(it.text, s.text), notice = null, quiet = null) }
        if (s.uris.isEmpty()) return
        container.scope.launch {
            val (photos, files) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val made = s.uris.map { u -> u to if (runCatching { ctx.contentResolver.getType(u) }.getOrNull()?.startsWith("image/") == true) ImagePrep.prepare(ctx, u) else null }
                made.mapNotNull { it.second as? Prepared.Ok } to made.filter { it.second !is Prepared.Ok }.map { it.first }
            }
            addImages(photos); addFiles(files, ctx.contentResolver)
        }
    }
    private fun upload(f: dev.dickey.hearth.model.BoxFile) {
        uploading.remove(f.uploadId)?.cancel()
        // Started after it is in the map, so a Remove that comes at once finds it.
        val job = container.scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) { container.uploads.run(f) { st -> _composer.update { s -> s.copy(files = s.files.map { if (it.uploadId == st.uploadId && it.profile == st.profile) st else it }) } } }
        uploading[f.uploadId] = job; job.start()
    }
    fun retryFile(uploadId: String) { _composer.value.files.firstOrNull { it.uploadId == uploadId && it.again }?.let(::upload) }
    fun removeFile(uploadId: String) {
        val f = _composer.value.files.firstOrNull { it.uploadId == uploadId } ?: return
        val job = uploading.remove(uploadId); job?.cancel()
        _composer.update { it.copy(files = it.files.filterNot { x -> x.uploadId == uploadId }, notice = null) }
        container.scope.launch { job?.join(); container.uploads.takeBack(f) }
    }
    /** A new chat goes to the profile on screen: files picked under another one are uploaded again, for this one. */
    private fun filesFor(p: String?) {
        p ?: return
        _composer.value.files.filter { it.profile != null && it.profile != p }.forEach { f ->
            uploading.remove(f.uploadId)?.cancel()
            val n = dev.dickey.hearth.model.BoxFile(f.uploadId, f.name, f.size, f.type, profile = p)
            _composer.update { s -> s.copy(files = s.files.map { if (it.uploadId == f.uploadId) n else it }) }
            upload(n)
        }
    }

    /** What waited is in the box again. Files are on the server already and go by their ids, in this chat only. */
    fun cleared(c: Cleared) {
        _composer.update { ComposerLogic.takenBack(it, c).let { after -> after.copy(tookBack = TookBack.of(it, after, c)) } }
        val offered = _composer.value.tookBack ?: return
        container.scope.launch { kotlinx.coroutines.delay(UNDO_CLEAR_MS); _composer.update { if (it.tookBack === offered) it.copy(tookBack = null) else it } }
    }

    fun clearQueue() { container.scope.launch {
        // The engine hands the messages back: they land in the box, so nothing the person typed or added is lost.
        val c = controller.clearQueue()
        if (c == null) notice("Couldn\u2019t clear the queue") else cleared(c)
    } }

    /** Undo of Clear: the messages wait for the run again, each as it was, and the box is what it was. */
    fun undoClear() {
        val t = _composer.value.tookBack ?: return
        if (!t.stillIn(_composer.value)) return
        if (!container.client.isConnected) { notice("Not connected"); return }
        if (blocked() != null) { notice(ChatSeats.NOT_SENT); return }
        // One tap, once.
        _composer.update { it.copy(tookBack = null) }
        container.scope.launch {
            // All on disk before the box lets go of them.
            val ids = t.each.map { SendIds.newId() }
            val kept = t.each.withIndex().all { (i, m) -> controller.keepOff(ids[i], m.text, m.images) }
            var out = false
            if (kept) _composer.update { out = t.stillIn(it); if (out) t.undo(it) else it }
            if (!out) { ids.forEach { container.sendLedger.remove(it); container.sendLedger.landed(it) }; if (!kept) notice(SAVE_FAILED); return@launch }
            // One that does not go shows as not sent, with Retry.
            t.each.forEachIndexed { i, m -> controller.send(m.text, m.images, ids[i], home = null) }
        }
    }

    fun removeImage(i: Int) = _composer.update { it.copy(attachments = it.attachments.filterIndexed { n, _ -> n != i }) }
    fun setDictationAvailable(v: Boolean) = _composer.update { if (it.dictationAvailable == v) it else it.copy(dictationAvailable = v) }
    fun setMicDenied(v: Boolean) = _composer.update { if (it.micDenied == v) it else it.copy(micDenied = v, notice = if (!v && it.notice == ChatLogic.MIC_OFF) null else it.notice) }

    fun send() {
        if (_composer.value.dict != null) { container.scope.launch { if (finishDictation(null)) sendNow() }; return }
        sendNow()
    }

    /** Answers on their way: a second tap comes before the first is seen in the chat. */
    private val answering = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** A choices tap or a form submit: goes out as the next user message, as if typed. */
    fun sendBlock(text: String) {
        if (!container.client.isConnected) { _composer.update { it.copy(notice = "Not connected") }; return }
        if (blocked() != null) { notice(ChatSeats.NOT_SENT); return }
        if (!answering.add(text)) return
        container.scope.launch {
            try { if (!sendKeepingId(text, emptyList(), SendIds.forSend(failed.value, text, emptyList()))) _composer.update { it.copy(notice = controller.state.value.error ?: "Couldn't send") } }
            finally { answering.remove(text) }
        }
    }

    /** Send under [cid], and remember it when the server did not take the message. [back] puts it where the person sees it again; the box is on disk before the kept copy stops counting as on its way. */
    private suspend fun sendKeepingId(text: String, images: List<dev.dickey.hearth.model.ImageData>, cid: String, back: (() -> Unit)? = null): Boolean {
        // With no box to come back to, a message that fails stays in the chat as a row instead.
        val ok = controller.send(text, images, cid, home = if (back != null) KeptSend.BOX else null, onFail = { failed.value = FailedSend(text, images, cid); back?.invoke(); saveBox() })
        if (ok) failed.update { if (it?.id == cid) null else it }
        return ok
    }

    private fun sendNow() {
        val s = _composer.value
        val typed = s.text.trim()
        if (typed.isEmpty() && s.attachments.isEmpty() && s.files.isEmpty()) return
        // A file that has not arrived cannot go: nothing is sent without it.
        s.files.firstOrNull { !it.ready }?.let { f -> notice(if (f.problem == null) "Still uploading ${f.name}" else "${f.name} didn\u2019t upload. Try again or remove it."); return }
        // More can be here than one message takes, when several came back from the queue.
        val most = container.projects.state.value.features.filesPerMessage
        if (s.files.size > most) { notice(dev.dickey.hearth.data.FileLogic.tooMany(most)); return }
        val goes = s.goes
        val slash = if (goes.isEmpty()) SlashCommands.forSend(typed, s.commands) else SlashSend.Message
        // A prefix several commands share: nothing happens, the text and the popup stay so the person can pick.
        if (slash == SlashSend.Hold) return
        val inv = (slash as? SlashSend.Run)?.invocation
        if (inv != null && inv.command.run != "prompt") { _composer.update { it.copy(text = "", notice = null, quiet = null) }; dispatch(inv); return }
        // A Claude Code skill or command goes out as a prompt, under its own name (a typed prefix or alias becomes the full name).
        val text = if (inv != null) (inv.command.slash + if (inv.args.isNotEmpty()) " " + inv.args else "") else typed
        // 1.29: the chat's own model was switched off: nothing goes out and nothing typed is lost; the line above the box says why.
        if (blocked() != null) { _composer.update { it.copy(notice = ChatSeats.NOT_SENT, quiet = null) }; return }
        // Offline: the message waits and goes when the connection is back (photos can't wait: they stay in the field).
        if (draft && container.client.isConnected) { startChat(text, goes); return }
        if (!container.client.isConnected) {
            if (goes.isNotEmpty()) { _composer.update { it.copy(notice = if (s.files.isEmpty()) "Can't send photos while offline" else "Can\u2019t send files while offline") }; return }
            _composer.update { SendIds.add(it, text, SendIds.forSend(failed.value, text, emptyList())).copy(text = "", notice = null) }
            return
        }
        // An id that was settled already is not reused: these words now are a new message.
        val cid = SendIds.forSend(failed.value, text, goes).let { if (container.sendLedger.get(it) == null && container.sendLedger.hasLeft(it)) SendIds.newId() else it }
        // On disk before the box empties: from here until the server answers, Android closing the app cannot lose it.
        keptThen(cid, text, goes) {
            // An older message that had come back into the box went with this text: its own copy is done.
            controller.sends?.dropBoxed(cid)
            emptyBox(s)
            container.scope.launch {
                sendKeepingId(text, goes, cid) { _composer.update { ComposerLogic.giveBack(it, text, goes).copy(notice = controller.state.value.error ?: "Couldn't send") } }
            }
        }
    }

    private val keeping = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Write the message down, then [then]. Text is a small file and is written here; pictures are megabytes, so they are
     * written off the main thread and the box empties only when they are on disk (a second tap on Send meanwhile does nothing).
     * When the phone cannot write, nothing is sent and everything stays in the box, with one line saying so.
     */
    private fun keptThen(cid: String, text: String, images: List<dev.dickey.hearth.model.ImageData>, failed: () -> Unit = {}, then: () -> Unit) {
        if (images.isEmpty()) { if (controller.keep(cid, text)) then() else { failed(); notice(SAVE_FAILED) }; return }
        if (!keeping.compareAndSet(false, true)) return
        container.scope.launch {
            val ok = try { controller.keepOff(cid, text, images) } finally { keeping.set(false) }
            if (ok) then() else { failed(); notice(SAVE_FAILED) }
        }
    }

    /** The box lets go of what was just sent from it ([sent] is the box as it was then); anything typed since stays. */
    private fun emptyBox(sent: ComposerState) = _composer.update { it.copy(text = if (it.text == sent.text) "" else it.text, attachments = if (it.attachments == sent.attachments) emptyList() else it.attachments,
        files = it.files.filter { f -> sent.files.none { s -> s.ready && s.uploadId == f.uploadId } }, notice = null) }.also { sent.files.forEach { f -> container.uploads.drop(f.uploadId) } }

    /** The first message of a new chat. Text only: the server creates the chat and sends it in one call. With photos: a draft, and the message goes over the socket once the chat is open. */
    fun startChat(text: String, images: List<dev.dickey.hearth.model.ImageData> = emptyList(), live: Boolean = false) {
        if (live && starting.value) return
        // Kept until the server has made the chat: if the app dies in between, the message is back in the new chat's box.
        val kid = SendIds.newId()
        val box = _composer.value
        // The chat goes where it was when it was sent, whatever is tapped while the server makes it.
        val project = if (live) null else draftProject()?.id
        starting.value = true
        if (text.isEmpty() && images.isEmpty()) { emptyBox(box); createChat(kid, text, images, live, project) }
        else keptThen(kid, text, images, failed = { starting.value = false }) { emptyBox(box); createChat(kid, text, images, live, project) }
    }

    /** The first message is on its way: the project can no longer be changed. */
    val starting = MutableStateFlow(false)
    /** The project the new chat will be in, if the server still has it. */
    private fun draftProject() = if (draft) container.projects.state.value.let { s -> if (s.available) s.byId(container.draftProjectNow()) else null } else null
    /** The chip: only the project of the new chat changes. Not once something was sent, or waits to be. */
    fun pickProject(project: String?) { if (draft && !starting.value && _composer.value.outbox.isEmpty()) container.setDraftProject(project) }

    private fun createChat(kid: String, text: String, images: List<dev.dickey.hearth.model.ImageData>, live: Boolean, inProject: String?) {
        container.scope.launch {
            try {
                val first = text.takeIf { images.isEmpty() && it.isNotEmpty() }
                // 1.29: a model picked for this chat is honoured whatever the profile's own engine is.
                val own = perChat() && draftModel.value != null
                val effort = draftEffort.value.takeUnless { ownAnswers() }
                val r = if (inProject != null) container.chatIndex.createIn(inProject, first, container.profiles.state.value.active, draftModel.value, effort, perChatModel = own)
                    else if (own && !live) container.chatIndex.createOwnModel(first, container.profiles.state.value.active, draftModel.value, effort)
                    else container.chatIndex.create(first, container.profiles.state.value.active, draftModel.value, if (live) "live" else null, effort)
                picks.created()
                // What was said in the new chat and has no text yet belongs to it.
                container.recordings.move(id, r.chat.id)
                // The project became plain chats a moment ago (on another device, too): this chat is a plain one, and the list learns it.
                if (inProject != null && r.chat.projectId == null && container.projects.state.value.features.projectToChats) container.scope.launch { container.projects.refresh() }
                if (images.isNotEmpty()) {
                    // With pictures the message goes over the socket once the new chat's screen is open. Its copy for the new
                    // chat is written before the new-chat copy goes, so the hand-over is never in memory only.
                    val cid = SendIds.newId()
                    val here = container.serverAddress()
                    container.sendLedger.fly(cid)
                    val kept = here != null && kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        container.sendLedger.put(KeptSend(cid, r.chat.id, container.sessionOf(r.chat.id), here, r.chat.profileId ?: container.profiles.state.value.active, text, images, KeptSend.FLIGHT)) != null
                    }
                    if (!kept) container.sendLedger.landed(cid)
                    container.pendingFirst[r.chat.id] = PendingFirst(text, images, if (kept) cid else null)
                }
                container.sendLedger.remove(kid)
                if (live) container.liveChat.value = r.chat.id
                container.sessions.openChat(r.chat.id)
                // Not before the screen has gone to the chat: the chip must not come back for a moment.
                kotlinx.coroutines.withTimeoutOrNull(5_000) { container.sessions.current.first { it != null } }
                starting.value = false
            } catch (e: Exception) {
                starting.value = false
                if (e is kotlinx.coroutines.CancellationException) throw e
                _composer.update { ComposerLogic.giveBack(it, text, images).copy(notice = if ((e as? dev.dickey.hearth.net.ChatsException)?.offline == true) "Offline" else (e.message ?: "Couldn't start the chat")) }
                saveBox(); container.sendLedger.remove(kid)
            }
        }
    }

    private suspend fun flushOutbox() {
        // One sender per chat: the hub may be sending this chat's queue because no screen was open a moment ago.
        val lock = controller.sends?.ledger?.lock(id)
        if (lock == null) flushLocked() else lock.withLock { flushLocked() }
    }

    private suspend fun flushLocked() {
        // First what was already on its way (it is older than anything that waits): settled, or the queue stays put.
        if (!draft && container.client.isConnected && !controller.settleFirst()) return
        while (true) {
            _composer.update { pruned(it) }
            val next = _composer.value.outbox.firstOrNull() ?: return
            // The id the message got when it was typed: however often the queue is tried, the server runs it once.
            val cid = _composer.value.outboxIds.first()
            if (blocked() != null) return
            // Typed too long ago to go by itself: it shows as not sent (in a new chat: back in the box) and the person decides.
            if (container.client.isConnected) {
                if (!draft && controller.expire(cid)) { _composer.update { SendIds.without(it, cid) }; continue }
                if (draft && container.sendLedger.get(cid)?.let { container.sendLedger.tooOld(it) } == true) { _composer.update { ComposerLogic.giveBack(SendIds.without(it, cid), next, emptyList()) }; saveBox(); container.sendLedger.remove(cid); continue }
            }
            if (draft || !container.client.isConnected || !controller.send(next, id = cid, home = KeptSend.QUEUE, auto = true)) { if (draft && container.client.isConnected) { _composer.update { SendIds.without(it, cid) }; startChat(next) }; return }
            _composer.update { SendIds.without(it, cid) }
        }
    }

    /** A popup row that runs at once: the field held only the typed prefix, so it empties. */
    fun runCommand(c: dev.dickey.hearth.model.CommandEntry) {
        if (c.run == "prompt") { _composer.update { it.copy(text = c.slash) }; sendNow(); return }
        _composer.update { it.copy(text = "", notice = null, quiet = null) }
        dispatch(SlashInvocation(c))
    }

    private fun dispatch(inv: SlashInvocation) {
        val c = inv.command
        container.scope.launch {
            when (c.run to c.target) {
                "client" to "new" -> if (!draft) { controller.persist(); container.newPlainChat() } else if (container.draftProjectNow() != null && !starting.value && _composer.value.outbox.isEmpty()) container.newPlainChat()   // the screen swaps to the empty new chat
                "client" to "compact" -> if (draft) notice("Nothing to compact") else controller.compact(inv.args)?.let { notice(it) }
                "picker" to "model" -> if (inv.args.isEmpty()) { sheet.value = ChatSheet.Model } else modelByName(inv.args)
                "picker" to "effort" -> if (ownAnswers()) notice(OwnModelLogic.NO_EFFORT) else if (inv.args.isEmpty()) { sheet.value = ChatSheet.Effort } else {
                    val l = EffortLogic.resolve(inv.args, effortLevels())
                    if (l == null) notice(EffortLogic.unknownLine(inv.args, effortLevels())) else pickEffort(l)
                }
                "panel" to "context" -> { sheet.value = ChatSheet.Context }
                "panel" to "usage" -> openPanel("usage")
                else -> {}
            }
        }
    }

    fun compactNow() = dispatch(SlashInvocation(SlashCommands.BUILTIN.last()))

    // ---- 1.15: model, effort and panels ----

    /** The profile this chat is in (null when the chat list doesn't know the chat: requests then name only the chat), and the models its picker offers. */
    fun profile() = container.profileOf(id)
    private val chatId: String? get() = id.ifEmpty { null }
    fun pickerModels(): List<dev.dickey.hearth.model.ModelInfo> = container.profiles.modelsFor(container.profiles.state.value, profile(), chatId, engine())
    suspend fun loadPickerModels() { container.profiles.loadModelsFor(profile()?.id, chatId); if (perChat()) container.profiles.loadAllowed(profile()?.id ?: container.profiles.state.value.active, chatId) }
    /** 1.29: the server lets each chat have its own model on either engine. */
    fun perChat(): Boolean = container.projects.state.value.features.perChatModel
    /** 1.29: every model with whether this profile may use it, or null (an older server, or not loaded yet: the old list shows). */
    fun allowedModels(): List<dev.dickey.hearth.model.ModelInfo>? = if (perChat()) container.profiles.allowedFor(container.profiles.state.value, profile()?.id ?: container.profiles.state.value.active, chatId)?.takeIf { it.isNotEmpty() } else null
    /** 1.29: why this chat's own model cannot answer now (switched off for the profile, no key, not signed in), or null when it can or the server has not said. */
    fun blocked(): String? {
        if (draft) return null
        val ref = controller.state.value.model ?: return null
        val m = allowedModels()?.firstOrNull { it.ref == ref } ?: return null
        val provider = container.profiles.state.value.providers.firstOrNull { it.id == ref.provider }?.name ?: (if (ref.provider == dev.dickey.hearth.data.ProfileEngines.CLAUDE) "Claude" else ref.provider)
        return dev.dickey.hearth.feature.profiles.AccessLogic.chatBlocked(m, provider, profile()?.name ?: "this profile")
    }
    /** Stop listening to this chat's session: the chat goes on in another one. */
    @Volatile var retired = false
    @Volatile private var gone = false
        private set
    fun retire() {
        if (retired) return; retired = true
        leaveDictation()
        container.chatTurns.merge(id, 1, Int::plus)
        _composer.value.let { c -> if (c.text.isNotEmpty() || c.attachments.isNotEmpty() || c.files.isNotEmpty()) container.composerCarry[id] = Carried(c.text, c.attachments, c.files) }
        controller.persist(); voice.end(); jobs.forEach { it.cancel() }; jobs.clear(); uploading.values.forEach { it.cancel() }; controller.stop()
    }
    /** The model the chat runs (or, for the new chat, will run). */
    fun currentModel(): dev.dickey.hearth.model.ModelRef? = (if (draft) draftModel.value ?: draftProject()?.model else controller.state.value.model) ?: profile()?.model
    /** The engine that runs this chat, or will run the new one. */
    fun engine(): String? = if (draft) OwnModelLogic.newChatEngine(ownModels(), profile()?.engine, currentModel()?.let { r -> allowedModels()?.firstOrNull { it.ref == r } })
        else if (controller.claude()) dev.dickey.hearth.data.ProfileEngines.CLAUDE else if (ownModels() && controller.durable() == true) dev.dickey.hearth.data.ProfileEngines.HEARTH else profile()?.engine
    /** The server lets a Claude Code chat answer with a model of the person's own provider. */
    fun ownModels(): Boolean = container.projects.state.value.features.claudeOwnModels
    /** This chat runs on Claude Code and an own model is chosen: no effort, no connectors, no plan limits. */
    fun ownAnswers(): Boolean = OwnModelLogic.answers(ownModels(), engine(), currentModel())
    /** The listed row of [m]. An own model is only ever itself: a Claude alias of the same id is another model. */
    fun listedRow(m: dev.dickey.hearth.model.ModelRef?): dev.dickey.hearth.model.ModelInfo? {
        val all = container.profiles.state.value.models
        if (ownModels() && m != null && m.provider != dev.dickey.hearth.data.ProfileEngines.CLAUDE) return (allowedModels().orEmpty() + all).firstOrNull { it.ref == m }
        return ModelLogic.find(m, pickerModels()) ?: all.firstOrNull { it.ref == m }
    }

    private suspend fun modelByName(arg: String) {
        dev.dickey.hearth.data.ProfilesRepository.modelKey(profile()?.id, chatId)?.let { k -> if (container.profiles.state.value.profileModels[k] == null) loadPickerModels() }
        if (container.profiles.state.value.models.isEmpty()) container.profiles.loadServer()
        // 1.29: first among this engine's models, then among every model this profile may use (the chat then changes engine).
        val m = ModelLogic.resolve(arg, OwnModelLogic.staying(ownModels(), engine(), pickerModels(), allowedModels()), engine()) ?: allowedModels()?.filter { it.usable != false }?.let { ModelLogic.resolve(arg, it, null) } ?: return notice("No model called ${arg.trim().take(32)}")
        if (pickModel(m)) { if (!perChat() || draft) quiet("Model: " + (dev.dickey.hearth.feature.profiles.ModelFormat.shortModelName(m.id, m.name) ?: m.id)) }
        else { notice(container.profiles.state.value.error ?: "Couldn't switch the model"); container.profiles.clearError() }
    }

    /** Use [m] from the next turn: the new chat remembers it for creation; an open chat switches on the server. */
    suspend fun pickModel(m: dev.dickey.hearth.model.ModelInfo): Boolean {
        if (draft) { draftModel.value = m.ref; return true }
        if (!perChat()) {
            if (!container.profiles.chooseModel(id, m.ref)) return false
            controller.modelChanged(m.ref, m.name); return true
        }
        // 1.29: the server decides whether this is the same engine (the model changes) or the other one (the chat goes on in another session).
        pickError.value = null
        return try {
            val r = container.projectsApi.setChatModel(id, m.ref)
            runCatching { container.settings.addRecentModel(m.provider, m.id, container.profiles.state.value.active) }
            if (r.switched) {
                r.handoff?.let { container.chatParts.switched(id, it) }
                sheet.value = null
                if (r.chat.sessionId != session) retire()
            } else {
                controller.modelChanged(m.ref, m.name)
                // Same engine: no card, one quiet line. Nothing else about the chat changed.
                quiet(HandoffLogic.sameEngine(dev.dickey.hearth.feature.profiles.ModelFormat.shortModelName(m.id, m.name) ?: m.id))
            }
            container.chatIndex.accept(r.chat)
            true
        } catch (e: dev.dickey.hearth.net.ProjectsException) { pickError.value = HandoffLogic.refused(e.code, e.message, e.offline); false }
    }

    /** The levels of the chat's model, for the effort sheet and `/effort <level>`. */
    fun effortLevels(): List<String> = if (ownAnswers()) emptyList() else EffortLogic.levels(ModelLogic.find(currentModel(), pickerModels()), engine())
    /** The effort in a word for the context sheet ("High", "Default" when nothing is set), or null when this model has no levels to choose. */
    fun effortLabel(): String? = if (effortLevels().isEmpty()) null else currentEffort()?.let(EffortLogic::label) ?: "Default"

    /** The effort now: what was just set, else what the stats said, else the profile's. */
    fun currentEffort(): String? = (if (draft) draftEffort.value else controller.state.value.thinkingLevel) ?: profile()?.thinking

    fun pickEffort(level: String) {
        sheet.value = null
        if (draft) { draftEffort.value = level; quiet(EffortLogic.doneLine(level)); return }
        container.scope.launch { val err = controller.setThinking(level); if (err == null) quiet(EffortLogic.doneLine(level)) else notice(err) }
    }

    private fun openPanel(name: String) {
        val title = name.replaceFirstChar { it.uppercase() }
        panel.value = PanelUi(name, title); sheet.value = ChatSheet.Panel(name)
        container.scope.launch {
            val r = container.commands.panel(name, profile()?.id, chatId)
            // Only into its own sheet: closed meanwhile, or another panel opened, and the answer is dropped.
            if (PanelLogic.accepts(sheet.value, name)) panel.value = r.fold({ PanelUi(name, it.title, it) }, { PanelUi(name, title, error = it.message ?: "Couldn't load $name") })
        }
    }

    fun stopRun() { container.scope.launch { controller.stopRun() } }

    /** A message that a Stop left unsent, and the person taps Retry on. */
    fun resendUnsent(n: Int) { if (blocked() != null) { notice(ChatSeats.NOT_SENT); return }; container.scope.launch { if (controller.resendUnsent(n)) flushOutbox() else if (controller.state.value.error == SAVE_FAILED) notice(SAVE_FAILED) } }

    /** Remove on a message shown as not sent: the person lets it go, and may take that back. */
    fun removeUnsent(n: Int) { container.scope.launch {
        val undo = controller.removeUnsent(n) ?: return@launch
        container.snacks.tryEmit(dev.dickey.hearth.feature.shell.Snack("Message removed", undo = { container.scope.launch { undo() } }))
    } }

    /** An outbox message (typed offline) that the person taps Retry on. */
    fun resendOutbox(i: Int) {
        val t = _composer.value.outbox.getOrNull(i) ?: return
        if (!container.client.isConnected) { notice("Offline"); return }
        if (blocked() != null) { notice(ChatSeats.NOT_SENT); return }
        _composer.update { SendIds.settled(it) }
        val cid = _composer.value.outboxIds.getOrNull(i) ?: return
        // On its way from here on (still on disk), so leaving the queue row does not drop it.
        if (!draft && !controller.keep(cid, t)) { notice(SAVE_FAILED); return }
        _composer.update { SendIds.without(it, cid) }
        // Never taken by the server yet: it goes again under its own id, and comes back to the queue when it still cannot go.
        if (draft) startChat(t) else container.scope.launch { if (!controller.send(t, id = cid, home = KeptSend.QUEUE)) { if (!container.sendLedger.hasLeft(cid)) _composer.update { SendIds.addFirst(it, t, cid).copy(notice = controller.state.value.error ?: "Couldn't send") } } else flushOutbox() }
    }

    /** Retry under a failed answer: the server took that message and ran it, so asking again is a new message with a new id. */
    fun retry() {
        val last = controller.state.value.transcript.items.lastOrNull { it is UserItem } as? UserItem ?: return
        if (blocked() != null) { notice(ChatSeats.NOT_SENT); return }
        container.scope.launch { controller.send(last.text, last.images) }
    }

    // ---- dictation: the mic fills the field and never sends ----

    /** Mic: tap to listen at the cursor, tap again to stop. The keyboard goes down while listening. */
    fun toggleDictation(cursor: Int) {
        if (_composer.value.dict != null) { container.scope.launch { finishDictation(null) }; return }
        val t = _composer.value.text
        val at = cursor.coerceIn(0, t.length)
        stopping = false
        dictSession = t.take(at) to t.drop(at)
        _composer.update { it.copy(dictating = true, dict = DictView(t.take(at), "", "", t.drop(at), status = dictStatus(dev.dickey.hearth.voice.DictPhase.Live)), notice = null, edit = false) }
        dictation.start()
    }

    /** The dictated words were tapped: stop listening and put the cursor there. */
    fun editDictation(offset: Int) { container.scope.launch { finishDictation(offset) } }

    fun stopDictation() { container.scope.launch { finishDictation(null) } }

    fun cancelDictation() { dictation.cancel(); dictSession = null; _composer.update { it.copy(dict = null, dictating = false) } }

    private fun dictStatus(phase: dev.dickey.hearth.voice.DictPhase) = dev.dickey.hearth.voice.SttModelLogic.status(phase, stopping, container.voiceModels() == true)

    /** Whoever takes it puts the words in the box: exactly one of finishing and leaving. */
    @Synchronized private fun takeSession(): Pair<String, String>? = dictSession.also { dictSession = null }

    private fun onDictation(u: dev.dickey.hearth.voice.DictationUi) {
        val (b, a) = dictSession ?: return
        if (!stopping && !u.active && u.state.done) { stopDictation(); return }
        _composer.update { if (it.dict == null) it else it.copy(dict = DictView(b, u.state.settled, u.state.partial, a, u.level, u.state.fallback, dictStatus(u.state.phase))) }
    }

    /** Ends the dictation and puts its words in the box. True when all of them came: only then may a waiting Send go. */
    private suspend fun finishDictation(offset: Int?): Boolean = finishing.withLock {
        val (b, a) = dictSession ?: return@withLock _composer.value.let { it.notice == null && it.recordings == null }
        stopping = true
        _composer.update { c -> c.copy(dict = c.dict?.copy(level = 0f, status = dictStatus(dev.dickey.hearth.voice.DictPhase.Live))) }
        val st = dictation.stop()
        // The screen was let go meanwhile: [leaveDictation] has the words.
        takeSession() ?: return@withLock false
        val view = DictView(b, st.settled, "", a)
        _composer.update {
            // Something came back into the box meanwhile (a message that was not sent): the words go after it.
            val same = it.text == b + a
            val text = if (same) view.text else dev.dickey.hearth.voice.joinWords(it.text, st.settled)
            it.copy(text = text, dict = null, dictating = false, cursor = (if (same) offset ?: view.spokenEnd else text.length).coerceIn(0, text.length), cursorSeq = it.cursorSeq + 1, edit = offset != null,
                // A recording that waits says so itself, with "Try again".
                notice = if (st.error != null && container.recordings.waiting.value[id]?.why == st.error) null else st.error ?: st.note ?: if (st.settled.isBlank() && !st.fallback) "Couldn't hear you" else null)
        }
        stopping = false
        st.error == null
    }

    /** Dictations whose text did not come are sent again, oldest first, to what this chat dictates with now. Their words go after what is in the box. */
    fun retryRecordings() {
        if (_composer.value.dict != null) return
        val clips = container.recordings.take(id)
        if (clips.isEmpty()) return
        _composer.update { it.copy(notice = null, quiet = dev.dickey.hearth.voice.SttModelLogic.WORKING) }
        container.scope.launch {
            val stt = container.sttOf { profile()?.id }
            var failed: String? = null
            for (clip in clips) {
                if (failed != null) { clip.failed(failed); continue }
                try {
                    val words = stt.transcribe(clip)
                    // The new chat may have got its id meanwhile: the words follow the recording.
                    val at = clip.chat ?: id
                    if (retired || gone || at != id) container.lateWords.deliver(at, "", words)
                    else { _composer.update { it.copy(text = dev.dickey.hearth.voice.joinWords(it.text, words), cursor = -1, cursorSeq = it.cursorSeq + 1) }; saveBox() }
                    clip.sent()
                } catch (e: Exception) {
                    clip.failed((e.message?.takeIf { e is dev.dickey.hearth.net.VoiceException || e is IllegalStateException } ?: "Can't reach the speech service").also { failed = it })
                    if (e is kotlinx.coroutines.CancellationException) throw e
                }
            }
            _composer.update { if (it.quiet == dev.dickey.hearth.voice.SttModelLogic.WORKING) it.copy(quiet = null) else it }
        }
    }
    fun dropRecordings() = container.recordings.drop(id)

    /** This screen goes for good while someone is dictating: what was heard goes into the box now, the last words follow when they come. */
    private fun leaveDictation() {
        letGoLate()
        val (b, a) = takeSession() ?: return
        val had = dictation.ui.value.state.spoken
        _composer.update { it.copy(text = if (it.text == b + a) DictView(b, had, "", a).text else dev.dickey.hearth.voice.joinWords(it.text, had), dict = null, dictating = false) }
        saveBox()
        container.scope.launch { container.lateWords.deliver(id, had, dictation.stop().settled) }
    }

    override fun onCleared() { gone = true; if (!retired) leaveDictation(); container.questions.seen(id); voice.end(); jobs.forEach { it.cancel() }; controller.stop() }

    class Factory(private val c: AppContainer, private val id: String, private val session: String = id) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST") override fun <T : ViewModel> create(modelClass: Class<T>): T = ChatViewModel(c, id, session) as T
    }
}

/** What the chat screen asks of the shell around it. */
class ShellActions(val openDrawer: () -> Unit = {}, val openSettings: () -> Unit = {}, val openStt: () -> Unit = {}, val profile: dev.dickey.hearth.feature.profiles.ProfileUi? = null, val openProfiles: () -> Unit = {},
    /** 1.29: open another page by its route (a project's changes, checks, page). */
    val go: (String) -> Unit = {},
    /** 1.29: "Make this a project" was chosen for this chat. */
    val makeProject: (String) -> Unit = {},
    /** From Home: a chat (true = out of the Inbox part), a project. */
    val openChat: (String, Boolean) -> Unit = { _, _ -> }, val openProject: (dev.dickey.hearth.model.Project) -> Unit = {})

/** The profile whose Connectors page a chat leads to, or null: an older server, or not a Claude chat. [own]: an own model answers in one. */
internal fun connectorsOf(f: dev.dickey.hearth.model.ServerFeatures, model: dev.dickey.hearth.model.ModelRef?, profile: String?, own: Boolean = false): String? =
    profile?.takeIf { f.connectors && (own || model?.provider == dev.dickey.hearth.data.ProfileEngines.CLAUDE) }

/** Home: the open chat, or the empty new chat when nothing is open. */
@Composable
fun ChatScreen(container: AppContainer, shell: ShellActions) {
    val id by container.sessions.current.collectAsState()
    val loaded by container.sessions.currentLoaded.collectAsState()
    if (!loaded) { androidx.compose.foundation.layout.Box(Modifier.fillMaxSize()); return }
    val current = id.orEmpty()
    key(current) { ChatBody(container, current, shell) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChatBody(container: AppContainer, id: String, shell: ShellActions) {
    val onOpenSettings = shell.openSettings; val onOpenStt = shell.openStt
    // 1.29: a chat that changed engine runs in another session; the screen then listens to that one (a fresh view model per change).
    val listed0 by container.chatIndex.chats.collectAsState()
    val mine0 = listed0.firstOrNull { it.id == id }
    // What the chat list knew about this chat when it was last open: the header says it before the server answers.
    val known = remember(id) { if (id.isEmpty()) emptyMap<String, String>() else container.transcripts.loadMeta(id) }
    val lastSeat = remember(id) { arrayOfNulls<ChatSeat>(1) }
    val seat = ChatSeats.seat(id, mine0, lastSeat[0], known).also { lastSeat[0] = it }
    val sid = seat.session
    // The switch may have been made on another device: what was typed here still comes along, and the old session is let go.
    val before = remember(id) { arrayOfNulls<ChatViewModel>(1) }
    before[0]?.takeIf { it.id == id && it.session != sid }?.retire()
    val vm: ChatViewModel = viewModel(key = ChatSeats.key(id, seat, if (id.isEmpty()) 0 else container.chatTurns[id] ?: 0), factory = ChatViewModel.Factory(container, id, sid))
    // A chat that was open before is still alive and does not start again: coming back to it makes it the one on screen.
    LaunchedEffect(vm) { if (id.isNotEmpty()) container.sessions.open.value = sid }
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val chat by vm.controller.state.collectAsState()
    val composer by vm.composer.collectAsState()
    val link by container.client.state.collectAsState()
    val voiceCfg by container.settings.voice.collectAsState(VoiceConfig())
    val stt by container.settings.stt.collectAsState(dev.dickey.hearth.data.SttConfig())
    val look by container.settings.appearance.collectAsState(dev.dickey.hearth.data.Appearance())
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    // A live chat goes on when the phone is turned; any other way off this screen hangs up (below).
    var voiceOpen by remember(vm) { mutableStateOf(container.liveHold.has(vm.voice)) }
    fun talk() { container.liveHold.take(vm.voice); vm.voice.start() }
    fun hangUp() { container.liveHold.end(); vm.voice.end(); voiceOpen = false }
    LaunchedEffect(chat.transcript.running) { while (chat.transcript.running) { now = System.currentTimeMillis(); delay(1000) } }
    val served by container.projects.state.collectAsState()
    val canDictate = dev.dickey.hearth.voice.SttModelLogic.available(served.features.voiceModels, stt.enabled)
    val canTalk = canDictate && voiceCfg.tts.enabled
    LaunchedEffect(vm, canDictate) { vm.setDictationAvailable(canDictate) }
    // Leaving the chat or the app ends a dictation; its words land in this chat's box. Turning the phone does not.
    val turning = { generateSequence(ctx) { (it as? android.content.ContextWrapper)?.baseContext }.filterIsInstance<android.app.Activity>().firstOrNull()?.isChangingConfigurations == true }
    androidx.compose.runtime.DisposableEffect(vm) { onDispose { if (!turning()) vm.stopDictation() } }
    // The chat stays in memory when it is left, and its live chat would go on listening with nothing on screen.
    androidx.compose.runtime.DisposableEffect(vm) { container.liveHold.shown(vm.voice); onDispose { container.liveHold.gone(vm.voice, turning()) } }
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_STOP) { if (!turning()) vm.stopDictation() }
    val gone by container.library.gone.collectAsState()
    val libVersion by container.library.version.collectAsState()
    LaunchedEffect(id, libVersion, link) { if (link == LinkState.Connected) container.library.refreshGone(id) }
    val focus by container.chatFocus.collectAsState()

    // About three seconds without the chat: from then on it is a reconnect, whatever the socket calls it.
    var slow by remember { mutableStateOf(false) }
    var opening by remember { mutableStateOf(true) }
    LaunchedEffect(chat.attached) { slow = false; opening = true; if (!chat.attached) { delay(1000); opening = false; delay(2000); slow = true } }
    val saved = SavedCopyLogic.line(chat.attached, vm.draft, link, slow, chat.failed, chat.errorCode, chat.transcript.items.isNotEmpty(), chat.savedAt, opening = opening)
    val connection = when (link) {
        LinkState.Connected, LinkState.Connecting, LinkState.Idle -> null
        is LinkState.Reconnecting -> if (chat.transcript.items.isEmpty() && !chat.attached) "Offline" else "Reconnecting…"
        else -> "Offline"
    }

    // Issue #8: the photo picker allows several images in one pass.
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(ImageLogic.MAX_PICKS)) { uris ->
        if (uris.isNotEmpty()) scope.launch { vm.addImages(kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { uris.map { uri -> ImagePrep.prepare(ctx, uri) } }) }
    }
    // Any file, as many as fit on a message.
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> vm.addFiles(uris, ctx.applicationContext.contentResolver) }
    val can by vm.can.collectAsState()
    val sideUi by vm.side.ui.collectAsState()
    LaunchedEffect(vm, link, served.features) { if (link == LinkState.Connected) vm.loadCan() }
    var pendingCursor by remember { mutableStateOf(0) }
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) { vm.setMicDenied(false); if (voiceOpen) talk() else vm.toggleDictation(pendingCursor) }
        else { vm.setMicDenied(true); if (!voiceOpen) vm.notice(ChatLogic.MIC_OFF) }
    }
    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    fun hasMic() = ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) { if (hasMic()) vm.setMicDenied(false) }
    val reduce = android.provider.Settings.Global.getFloat(ctx.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    val env = remember(vm, reduce, gone, focus) {
        dev.dickey.hearth.reply.ReplyEnv(
            files = container.files, checks = vm.checks, diagrams = container.diagrams, state = vm.replyState, reduceMotion = reduce,
            saveFile = { path, name -> dev.dickey.hearth.reply.saveToDownloads(ctx, container.files, path, name) },
            session = id, artifactGone = { it in gone }, focusEntry = focus?.takeIf { it.chat == id }?.message, focusDone = { container.chatFocus.value = null },
            send = vm::sendBlock, blocks = dev.dickey.hearth.reply.PrefsBlockStore(ctx), devices = container.devices, cacheDir = ctx.cacheDir,
            openMaps = { uri -> runCatching { ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(uri)).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess },
        )
    }

    val ps by container.profiles.state.collectAsState()
    val accents by container.profiles.accents.collectAsState()
    // The model picker: the short name sits in the composer row; a pick switches this conversation, then offers the profile default.
    val recentKeys by container.settings.recentModelsFor(ps.active).collectAsState(emptyList())
    val sheet by vm.sheet.collectAsState()
    val modelSheet = sheet == ChatSheet.Model
    var pickedModel by remember { mutableStateOf<dev.dickey.hearth.model.ModelInfo?>(null) }
    var madeDefault by remember { mutableStateOf(false) }
    var refreshingModels by remember { mutableStateOf(false) }
    // The project of the new chat, and its model where nothing else was picked (the server's own rule).
    val projectsNow by container.projects.state.collectAsState()
    val draftIn by container.draftProject.collectAsState()
    val draftProject = projectsNow.takeIf { it.available && vm.draft }?.byId(draftIn)
    val pickedDraft by vm.draftModel.collectAsState()
    val dm = pickedDraft ?: draftProject?.model
    // The listed name first (the server names Claude Code aliases such as opus[1m] or best), then the stats' name, then the id.
    val listed = vm.pickerModels()
    fun listedRow(m: dev.dickey.hearth.model.ModelRef?) = vm.listedRow(m)
    val own = vm.ownAnswers()
    // A Claude Code model is named with its version ("Opus 5.6"): the one that answered in this chat when known, else the listed one.
    val modelLabel = (if (vm.draft) dm?.let { m -> dev.dickey.hearth.feature.profiles.ModelFormat.chatLabel(m, null, listedRow(m)) } else null)
        ?: dev.dickey.hearth.feature.profiles.ModelFormat.chatLabel(chat.model, chat.modelRan, listedRow(chat.model), chat.modelName)
        ?: ps.current?.model?.let { m -> dev.dickey.hearth.feature.profiles.ModelFormat.chatLabel(m, null, listedRow(m)) }
        ?: known["model"]
    val modelFam = (if (vm.draft) dm else chat.model ?: ps.current?.model).let { m -> dev.dickey.hearth.ui.components.ModelFamilies.of(m?.modelId, m?.let { r -> ps.models.firstOrNull { it.ref == r }?.name } ?: chat.modelName, m?.provider) }
    if (modelSheet) {
        // 1.15: only the models of this profile's engine (the server filters with ?profile=; an older one is filtered here).
        LaunchedEffect(Unit) { if (ps.models.isEmpty()) container.profiles.loadServer(); vm.loadPickerModels(); container.profiles.loadProviders() }
        val allowedList = vm.allowedModels()
        val pickError by vm.pickError.collectAsState()
        dev.dickey.hearth.feature.profiles.ModelSheet(
            allowed = allowedList != null, locked = if (allowedList != null && !vm.draft && chat.transcript.running) HandoffLogic.BUSY else null,
            onLogins = if (allowedList != null) ps.current?.id?.let { pid -> { vm.sheet.value = null; shell.go("profile/$pid") } } else null,
            models = allowedList ?: listed, providerNames = ps.providers.associate { it.id to it.name } + (dev.dickey.hearth.data.ProfileEngines.CLAUDE to "Claude Code"), current = (if (vm.draft) dm else chat.model) ?: ps.current?.model,
            recent = recentKeys.mapNotNull { k -> k.split("|").takeIf { it.size == 2 }?.let { dev.dickey.hearth.model.ModelRef(it[0], it[1]) } },
            // A Claude Code profile's default stays a Claude model: an own one is picked per chat.
            profileName = ps.current?.takeIf { ps.available == true && !OwnModelLogic.answers(vm.ownModels(), it.engine, pickedModel?.ref) }?.name, picked = pickedModel, defaulted = madeDefault,
            onPick = { m -> container.scope.launch { if (vm.pickModel(m)) { pickedModel = m; madeDefault = false } } },
            onMakeDefault = { val m = pickedModel; val pid = ps.current?.id; if (m != null && pid != null) container.scope.launch { madeDefault = container.profiles.makeDefault(pid, m.ref) } },
            onDismiss = { vm.sheet.value = null; pickedModel = null; madeDefault = false; container.profiles.clearError(); vm.pickError.value = null }, error = pickError ?: ps.error, refreshing = refreshingModels,
            onRefresh = { container.scope.launch { refreshingModels = true; container.profiles.refreshModels(); vm.loadPickerModels(); refreshingModels = false } },
        )
    }
    // 1.15: /effort, /context and /usage.
    when (sheet) {
        ChatSheet.Effort -> EffortSheet(vm.effortLevels(), vm.currentEffort(), modelLabel, onPick = vm::pickEffort, onDismiss = { vm.sheet.value = null })
        ChatSheet.Context -> ContextSheet(chat.usage, canCompact = link == LinkState.Connected && !vm.draft && !chat.transcript.running && chat.compactingSince == null,
            onCompact = { vm.sheet.value = null; vm.compactNow() }, onDismiss = { vm.sheet.value = null }, model = modelLabel, modelFamily = modelFam, onModel = { vm.sheet.value = ChatSheet.Model },
            effort = vm.effortLabel(), onEffort = { vm.sheet.value = ChatSheet.Effort })
        is ChatSheet.Panel -> { val p by vm.panel.collectAsState(); p?.let { PanelSheet(it, onDismiss = { vm.sheet.value = null }) } }
        else -> {}
    }

    // ---- 1.13 header: menu, title (tap: Pin / Rename / Delete), New chat ----
    val chats by container.chatIndex.chats.collectAsState()
    val me = chats.firstOrNull { it.id == id }
    before[0] = vm
    // 1.29: a chat that changed engine: its handoff, and the parts it left (read when the screen opens on it).
    val partsNow by container.chatParts.state.collectAsState()
    val handoffNow = if (id.isEmpty()) null else HandoffLogic.current(partsNow[id], vm.session)
    LaunchedEffect(id, vm.session, me?.engineSwitches, link) { if (id.isNotEmpty() && link == LinkState.Connected && (vm.session != id || (me?.engineSwitches ?: 0) > 0)) container.chatParts.load(id) }
    // 1.29: the chat's own model was switched off (or lost its key) for this profile: say so above the message box; nothing answers with another model.
    LaunchedEffect(id, link, vm.ownModels(), if (vm.ownModels()) ps.active else null) { if ((id.isNotEmpty() || vm.ownModels()) && link == LinkState.Connected && vm.perChat()) container.profiles.loadAllowed(vm.profile()?.id ?: container.profiles.state.value.active, id.ifEmpty { null }) }
    val blockedLine = if (chat.model == null) null else vm.blocked()
    val projectNow = draftProject ?: projectsNow.takeIf { it.available }?.byId(me?.projectId)
    val projectLine = projectNow?.takeIf { dev.dickey.hearth.feature.projects.ChangesLogic.chatLine(it, projectsNow.features, null) }
    // The project page's "Fix the checks": sent once, by the chat it is for and no other.
    val asked by container.chatAsk.collectAsState()
    LaunchedEffect(asked, id) { asked?.let { a -> if (id.isNotEmpty() && a.isFor(id, System.currentTimeMillis()) && container.chatAsk.compareAndSet(a, null)) vm.sendBlock(a.text) } }
    val accentNow = Hearth.colors.accent
    val knownProfile = remember(known, accents, accentNow) {
        ChatMeta.profile(known)?.let { (pid, name, icon) ->
            val item = dev.dickey.hearth.feature.profiles.ProfileItem(pid, name, accents[pid]?.let { androidx.compose.ui.graphics.Color(it.value) } ?: accentNow, 0, icon)
            dev.dickey.hearth.feature.profiles.ProfileUi(item, listOf(item))
        }
    }
    val activeProfile = shell.profile?.active
    LaunchedEffect(id, me?.title, modelLabel, activeProfile?.id, activeProfile?.name, activeProfile?.icon, me?.sessionId, me?.engineSwitches) {
        val meta = ChatMeta.of(me?.title, modelLabel, activeProfile?.id, activeProfile?.name, activeProfile?.icon, me?.sessionId?.takeIf { it != id }, me?.engineSwitches ?: 0)
        if (id.isNotEmpty() && me != null && meta != known) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { container.transcripts.saveMeta(id, meta) }
    }
    var titleSheet by remember { mutableStateOf(false) }
    var finding by androidx.compose.runtime.saveable.rememberSaveable(id) { mutableStateOf(false) }
    // The new chat's project, on a chip over the message box until the first message goes.
    val starting by vm.starting.collectAsState()
    val cameFrom by container.cameFrom.collectAsState()
    var projectSheet by remember { mutableStateOf(false) }
    val choices = remember(projectsNow, cameFrom) { if (projectsNow.available) ProjectLogic.newChatChoices(projectsNow.projects, cameFrom) else emptyList() }
    val chip = vm.draft && !starting && composer.outbox.isEmpty() && (choices.isNotEmpty() || draftProject != null)
    if (projectSheet && chip) ProjectPickSheet(choices, draftProject?.id, onPick = vm::pickProject, onDismiss = { projectSheet = false })
    var renaming by remember { mutableStateOf(false) }
    val header = dev.dickey.hearth.feature.shell.ChatHeaderUi(
        id = id.ifEmpty { null }, title = if (id.isEmpty()) "New chat" else (me?.title ?: known["title"] ?: "Chat"), kind = me?.kind ?: dev.dickey.hearth.data.ChatKind.Chat,
        unreadElsewhere = chats.any { it.unread && it.id != id }, onMenu = shell.openDrawer, onTitle = { titleSheet = true }, profile = shell.profile ?: knownProfile, onProfile = shell.openProfiles,
        onNewChat = { scope.launch { if (!vm.draft) vm.controller.persist(); container.newPlainChat() } }, canNew = id.isNotEmpty() || (draftProject != null && !starting && composer.outbox.isEmpty()),
    ).let { h ->
        // 1.29: a project chat is headed by its project.
        val pr = projectNow
        if (pr == null) h else h.copy(title = pr.name, subtitle = dev.dickey.hearth.feature.projects.ProjectLogic.subtitle(pr, me?.title, id.isEmpty()), profile = null,
            onTitle = { if (id.isEmpty()) shell.go("project/${pr.id}") else titleSheet = true })
    }
    // Opening a chat reads it.
    LaunchedEffect(id, me?.unread) { if (id.isNotEmpty() && me?.unread == true) container.chatIndex.markRead(id) }
    if (titleSheet && me != null) dev.dickey.hearth.feature.shell.ChatActionsSheet(
        me, listOfNotNull(ps.profiles.firstOrNull { it.activeTopic == id }?.name ?: ps.current?.name, modelLabel).joinToString(" · ").ifEmpty { null },
        onPin = { titleSheet = false; scope.launch { container.chatIndex.setPinned(id, !me.pinned); container.snacks.tryEmit(dev.dickey.hearth.feature.shell.Snack(if (me.pinned) "Unpinned" else "Pinned")) } },
        onRename = { titleSheet = false; renaming = true },
        onDelete = { titleSheet = false; container.deleteChat(id, me.title, reopen = true) },
        onDismiss = { titleSheet = false },
        onFind = { titleSheet = false; finding = true },
        onProject = projectNow?.let { pr -> { titleSheet = false; shell.go("project/${pr.id}") } },
        onMakeProject = if (projectsNow.available && me.projectId == null && me.kind == dev.dickey.hearth.data.ChatKind.Chat) ({ titleSheet = false; shell.makeProject(id) }) else null,
    )
    if (renaming && me != null) dev.dickey.hearth.ui.components.EditDialog("Rename", me.title, onSave = { t -> renaming = false; scope.launch { if (!container.chatIndex.rename(id, t)) vm.notice("Couldn't rename") } }, onDismiss = { renaming = false })
    // Read aloud: one message at a time; tap again to stop.
    var speaking by remember { mutableStateOf<String?>(null) }
    var speakJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    // New chat: just the mark. No canned questions: they were never the person's own.
    val draftProfile by vm.draftProfile.collectAsState()
    val homeState by container.layout.state.collectAsState()
    val home = homeState.of(ps.active)
    val empty: (@Composable () -> Unit)? = if (!vm.draft) null else ({
        // 1.14: a new chat always goes into the active profile; no profile chips here. A new chat of a project is about that project: no Home.
        if (draftProject != null || home.shown?.sections.isNullOrEmpty() && !home.notice) dev.dickey.hearth.feature.shell.NewChatEmpty(emptyList(), ps.active, {}, modifier = Modifier.fillMaxSize())
        else dev.dickey.hearth.feature.home.HomeRoute(container, home, vm::putPrompt, shell.openChat, shell.openProject, shell.go)
    })

    // Shared by another app, for this chat and no other.
    val handed by container.shareFor.collectAsState()
    LaunchedEffect(handed, id) { handed?.let { h -> if (h.first == id && container.shareFor.compareAndSet(h, null)) vm.addShared(h.second, ctx.applicationContext) } }
    val asks by container.questions.state.collectAsState()
    // "Something else" in the Inbox: once the page has slid in (a page change puts the keyboard away).
    val writeIn by container.writeIn.collectAsState()
    LaunchedEffect(writeIn, id) { if (writeIn != null && writeIn == id) { kotlinx.coroutines.delay(400); if (container.writeIn.compareAndSet(id, null)) vm.write() } }
    val authors = remember(chat.transcript.items, vm.ownModels(), vm.engine(), ps) {
        if (!vm.ownModels() || vm.engine() != dev.dickey.hearth.data.ProfileEngines.CLAUDE) emptyMap()
        else OwnModelLogic.authors(chat.transcript.items).mapValues { (_, m) ->
            val row = listedRow(m)
            AnswerAuthor(dev.dickey.hearth.feature.profiles.ModelFormat.chatLabel(m, m.modelId, row) ?: m.modelId, dev.dickey.hearth.ui.components.ModelFamilies.of(m.modelId, row?.name, m.provider))
        }
    }
    // The page that this chat changed: Undo is there while it is still that one.
    val pages by container.pages.state.collectAsState()
    dev.dickey.hearth.feature.projects.KnowPage(container, remember(chat.transcript.items) { chat.transcript.items.firstNotNullOfOrNull { (it as? StepItem)?.layout?.project } })
    fun undoPage(ch: dev.dickey.hearth.feature.home.LayoutChange) { container.pages.back(ch, done = { container.snacks.tryEmit(dev.dickey.hearth.feature.shell.Snack(dev.dickey.hearth.feature.home.LayoutLogic.PAGE_AS_BEFORE)) }) { line -> container.snacks.tryEmit(dev.dickey.hearth.feature.shell.Snack(line)) } }
    // Live cards in the answers: asked for only when one stands here, and only while this chat is on screen.
    val lives by container.lives.state.collectAsState()
    val cardsNow by container.chatCards.state.collectAsState()
    val hasCards = remember(chat.transcript.items, chat.history) { (listOf(chat.transcript) + chat.history).any { t -> dev.dickey.hearth.feature.live.ChatCardsLogic.any(t.items) } }
    val withCards = served.features.chatCards && id.isNotEmpty()
    dev.dickey.hearth.feature.live.LookWhileSeen(id.takeIf { withCards && hasCards && link == LinkState.Connected }, container.chatCards::look)
    val cardsHere = if (withCards) cardsNow[id] else null
    val cards = remember(withCards, cardsHere, lives.reading, link, me?.projectId) { if (!withCards) null else dev.dickey.hearth.feature.live.ChatCardsUi(
        cardsHere?.all.orEmpty(), cardsHere?.loaded == true, link == LinkState.Connected, lives.reading,
        onRefresh = { c -> cardsHere?.profile?.let { p -> container.scope.launch { container.lives.refresh(p, c, inChat = id)?.let { container.snacks.tryEmit(dev.dickey.hearth.feature.shell.Snack(it)) } } } },
        onSwitch = { c, on -> cardsHere?.profile?.let { p -> container.scope.launch { container.lives.switch(p, c, on, inChat = id)?.let { container.snacks.tryEmit(dev.dickey.hearth.feature.shell.Snack(it)) } } } },
        onKeep = { c, page, atEnd -> container.chatCards.keep(id, c, page, me?.projectId, quiet = atEnd) },
        onLiveCards = { cardsHere?.profile?.let { shell.go(dev.dickey.hearth.feature.live.liveRoute(it)) } },
    ) }
    val actions = ChatActions(
        find = if (finding && id.isNotEmpty()) FindUi(chat.older, vm.controller::loadOlder, { finding = false }) else null,
        cards = cards,
        canUndoHome = { ch -> if (ch.project != null) container.pages.inUse(ch, pages) && served.features.projectCards && served.byId(ch.project)?.archived != true else home.custom && home.profile == ch.profile && home.rev == ch.rev },
        onUndoHome = { ch -> if (ch.project != null) undoPage(ch) else container.layout.back(ch.previous, done = { container.snacks.tryEmit(dev.dickey.hearth.feature.shell.Snack(dev.dickey.hearth.feature.home.LayoutLogic.AS_BEFORE)) }) { line -> container.snacks.tryEmit(dev.dickey.hearth.feature.shell.Snack(line)) } },
        questions = remember(asks, id) { QuestionText.cards(asks, id) }, onAnswer = { card, label -> container.scope.launch { container.questions.answer(card.asked, label) } }, onWrite = vm::write,
        head = if (id.isNotEmpty() && (vm.session != id || (me?.engineSwitches ?: 0) > 0)) ({ handoffNow?.let { h -> HandoffCard(HandoffLogic.ui(h, sent = !h.pending || chat.transcript.items.any { it is UserItem })) } }) else null,
        aboveComposer = if (projectLine == null && blockedLine == null && !chip) null else ({
            projectLine?.let { pr -> dev.dickey.hearth.feature.projects.ProjectChatLine(container, pr, shell.go) }
            blockedLine?.let { dev.dickey.hearth.feature.projects.Notice(it, Modifier.padding(horizontal = 12.dp, vertical = 4.dp), tone = dev.dickey.hearth.feature.projects.Tone.Act, actions = listOf("Pick a model" to { vm.sheet.value = ChatSheet.Model })) }
            if (chip) ProjectPickChip(draftProject?.name) { projectSheet = true }
        }),
        onSide = if (served.features.sideQuestions && can?.sideQuestions?.ok == true) ({ vm.side.open(vm.composer.value.text) }) else null, side = sideUi.waiting, onShowSide = vm.side::show,
        can = can, onAgain = if (served.features.again) ({ m, change -> if (vm.blocked() != null) vm.notice(ChatSeats.NOT_SENT) else vm.again.open(m.entryId!!, change) }) else null,
        header = header, empty = empty, onReconnect = vm::reconnect, onResendOutbox = vm::resendOutbox, onResendUnsent = vm::resendUnsent, onRemoveUnsent = vm::removeUnsent,
        saved = saved, effort = vm.effortLabel(), onEffort = { vm.sheet.value = ChatSheet.Effort },
        speaking = speaking, onSpeak = { key, text ->
            if (speaking == key) { speakJob?.cancel(); speaking = null } else {
                speakJob?.cancel(); speaking = key
                speakJob = scope.launch { try { container.speech.speak(text) } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; vm.notice(e.message ?: "Couldn't speak") } finally { if (speaking == key) speaking = null } }
            }
        },
        modelName = modelLabel, modelFamily = modelFam, onModel = { vm.sheet.value = ChatSheet.Model }, onRunCommand = vm::runCommand,
        onMoreEarlier = vm.controller::loadMoreEarlier,
        onText = vm::text,
        onSend = {
            if (ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            vm.send()
        },
        onStop = vm::stopRun, speed = vm.controller::speed,
        onSendText = vm::sendBlock,
        onAttach = { pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
        onFile = if (served.features.attachments && can?.files?.ok != false) ({ pickFiles.launch(arrayOf("*/*")) }) else null,
        onConnectors = connectorsOf(served.features, (if (vm.draft) dm else chat.model) ?: ps.current?.model, vm.profile()?.id ?: ps.current?.id, own)?.let { pid -> { shell.go(dev.dickey.hearth.feature.profiles.connectorsRoute(pid)) } },
        connectorsNote = if (own) OwnModelLogic.CONNECTORS_OFF else null, authors = authors,
        onRemoveFile = vm::removeFile, onRetryFile = vm::retryFile,
        onRemoveAttachment = vm::removeImage,
        onVoiceMode = {
            if (vm.draft) { vm.startChat("", live = true) } else {
            if (composer.dict != null) vm.stopDictation()       // stops listening, keeps what was heard in the draft
            voiceOpen = true; if (canTalk) { if (hasMic()) talk() else micPermission.launch(Manifest.permission.RECORD_AUDIO) }
            }
        },
        onDictate = { cursor ->
            when {
                composer.dict != null -> vm.toggleDictation(cursor)
                !canDictate -> onOpenStt()
                link != LinkState.Connected -> vm.notice("Dictation needs the server")
                !hasMic() && composer.micDenied -> vm.notice(ChatLogic.MIC_OFF)
                !hasMic() -> { pendingCursor = cursor; micPermission.launch(Manifest.permission.RECORD_AUDIO) }
                else -> vm.toggleDictation(cursor)
            }
        },
        onEditDictation = vm::editDictation, onRetryRecording = vm::retryRecordings, onDropRecording = vm::dropRecordings,
        onOpenMicSettings = { ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.fromParts("package", ctx.packageName, null))) },
        onCompact = vm::compactNow,
        onRetry = vm::retry,
        onApprove = { id, allow -> container.scope.launch { vm.controller.answerApproval(id, allow) } },
        onAlways = { approval -> container.scope.launch {
            val ask = chat.approvals.firstOrNull { it.id == approval }?.connector
            if (ask != null && vm.controller.alwaysAllow(approval)) container.snacks.tryEmit(dev.dickey.hearth.feature.shell.Snack(dev.dickey.hearth.feature.profiles.ConnectorLogic.alwaysSaid(ask), undo = { container.scope.launch {
                try { container.setAlways(id, ask, false) } catch (e: dev.dickey.hearth.net.ProjectsException) { container.snacks.tryEmit(dev.dickey.hearth.feature.shell.Snack("Still always allowed. Change it under Connectors.")) }
            } }))
        } },
        onClearQueue = vm::clearQueue, onUndoClear = vm::undoClear,
    )
    val againUi by vm.again.ui.collectAsState()
    // The new version is in the chat: whatever became of the answer to the request, it was sent.
    LaunchedEffect(chat.transcript.rewinds) { vm.again.arrived(chat.transcript.rewinds.values) }
    againUi?.let { AgainHost(it, vm.again::text, vm.again::send, vm.again::close, vm.again::cancel) }
    SideHost(sideUi, env, vm.side, vm::askedAside)
    // From a home-screen widget: Live or Transcribe, once the chat is attached.
    val widgetCmd by container.chatCommand.collectAsState()
    LaunchedEffect(widgetCmd, chat.attached) {
        val cmd = widgetCmd
        if (cmd != null && vm.draft && cmd == dev.dickey.hearth.widget.WidgetIntents.LIVE) {
            container.chatCommand.value = null; vm.startChat("", live = true)
            return@LaunchedEffect
        }
        if (cmd != null && vm.draft) { container.chatCommand.value = null; actions.onDictate(0); return@LaunchedEffect }
        if (cmd != null && chat.attached) { container.chatCommand.value = null; if (cmd == dev.dickey.hearth.widget.WidgetIntents.LIVE) actions.onVoiceMode() else actions.onDictate(0) }
    }
    // The chat that was just made for live: only its own screen may take that, once.
    val liveChat by container.liveChat.collectAsState()
    LaunchedEffect(liveChat, chat.attached) {
        val made = liveChat ?: return@LaunchedEffect
        if (vm.draft) return@LaunchedEffect
        // Somebody went to another chat meanwhile: it must not start to listen when they come by later.
        if (made != id) { container.liveChat.compareAndSet(made, null); return@LaunchedEffect }
        if (chat.attached && container.liveChat.compareAndSet(made, null)) actions.onVoiceMode()
    }
    // The chat stays underneath; live chat is a mode, so it slides up from the bottom over it (opaque, no fade) and back down.
    // The plan limits are Claude's: nothing to warn about while an own model answers.
    ChatContent(connection, if (own) chat.copy(rateLimit = null) else chat, now, composer, actions, env)
    androidx.compose.animation.AnimatedVisibility(
        voiceOpen,
        enter = androidx.compose.animation.slideInVertically(Motion.enterSpec()) { it },
        exit = androidx.compose.animation.slideOutVertically(Motion.exitSpec()) { it },
    ) {
        androidx.activity.compose.BackHandler { hangUp() }
        val ui by vm.voice.ui.collectAsState()
        androidx.compose.runtime.DisposableEffect(Unit) {
            dev.dickey.hearth.notify.LiveService.start(ctx)
            container.liveEnd = { hangUp() }
            container.liveOpen.value = true
            val window = (ctx as? android.app.Activity)?.window
            window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            onDispose {
                window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                if (!turning() || !container.liveHold.has(vm.voice)) {
                    container.liveEnd = null
                    container.liveOpen.value = false
                    dev.dickey.hearth.notify.LiveService.stop(ctx)
                }
            }
        }
        androidx.compose.foundation.layout.Box(Modifier.fillMaxSize().background(Hearth.colors.background)) {
            VoiceModeContent(ui, canTalk, vm.voice::toggleMute, { hangUp() },
                onOpenSettings = { hangUp(); onOpenSettings() }, onInterrupt = vm.voice::interrupt)
        }
    }
}

/** What a chat's header needs before the server answers (title, model, profile), as kept beside its saved copy. Pure. */
object ChatMeta {
    fun of(title: String?, model: String?, profileId: String?, profileName: String?, profileIcon: String?, session: String? = null, switches: Int = 0): Map<String, String> = buildMap {
        // 1.29: the session the chat runs in after an engine switch, so a cold start offline opens the right part.
        if (!session.isNullOrBlank()) { put("session", session); put("switches", switches.coerceAtLeast(1).toString()) }
        if (!title.isNullOrBlank()) put("title", title)
        if (!model.isNullOrBlank()) put("model", model)
        if (!profileId.isNullOrBlank() && !profileName.isNullOrBlank()) { put("profileId", profileId); put("profileName", profileName); put("profileIcon", profileIcon.orEmpty()) }
    }

    /** The profile kept in [meta] as (id, name, icon), or null when none was. */
    fun profile(meta: Map<String, String>): Triple<String, String, String>? {
        val id = meta["profileId"]?.takeIf { it.isNotBlank() } ?: return null
        val name = meta["profileName"]?.takeIf { it.isNotBlank() } ?: return null
        return Triple(id, name, meta["profileIcon"].orEmpty())
    }
}

/** What was in the box when a chat went over to another session. */
data class Carried(val text: String, val images: List<dev.dickey.hearth.model.ImageData> = emptyList(), val files: List<dev.dickey.hearth.model.BoxFile> = emptyList())

/** How long Undo stays where Clear was. */
private const val UNDO_CLEAR_MS = 10_000L

object ComposerLogic {
    const val SENT_AFTER_ALL = "That message was sent after all"

    /** The files of a message that came back: the server has them already. */
    private fun back(images: List<dev.dickey.hearth.model.ImageData>) = images.mapNotNull { i -> i.file?.let { f -> dev.dickey.hearth.model.BoxFile(f.id, f.name, f.size, f.type, sent = f, received = f.size, ready = true) } }
    /** The box with what [images] holds: pictures and files each in their own place. */
    fun with(s: ComposerState, images: List<dev.dickey.hearth.model.ImageData>): ComposerState = s.copy(attachments = images.filter { it.file == null }, files = back(images))

    /** A message that did not go out returns to the box, above anything typed or added since. */
    fun giveBack(s: ComposerState, text: String, images: List<dev.dickey.hearth.model.ImageData>): ComposerState =
        s.copy(text = if (s.text.isBlank()) text else if (text.isBlank()) s.text else text + "\n\n" + s.text, attachments = images.filter { it.file == null } + s.attachments, files = back(images) + s.files)

    /** Messages taken back from the queue go under what is typed now. */
    fun takenBack(s: ComposerState, c: Cleared): ComposerState = s.copy(
        text = listOf(s.text, c.text).filter { it.isNotBlank() }.joinToString("\n\n"),
        attachments = s.attachments + c.images.filter { it.file == null }, files = s.files + back(c.images),
        notice = if (c.mayBeRead) MAY_BE_READ else s.notice)
    const val MAY_BE_READ = "Claude may have read this already"

    /** A kept message is being sent by the chat itself after a restart: the copy the box still showed (it had not been emptied on disk yet) goes. */
    fun afterKept(s: ComposerState, kept: String): ComposerState =
        if (kept.isBlank()) s
        else if (s.text.trim() == kept.trim()) s.copy(text = "")
        else if (s.text.startsWith(kept + "\n\n")) s.copy(text = s.text.removePrefix(kept + "\n\n"))
        else s

    /** The first message of a new chat that was on its way when the app died: back in the box, unless the box still holds it. */
    fun keptBack(s: ComposerState, text: String, images: List<dev.dickey.hearth.model.ImageData>): ComposerState =
        if (text.isNotBlank() && (s.text.trim() == text.trim() || s.text.startsWith(text + "\n\n"))) (if (s.goes.isEmpty()) with(s, images) else s) else giveBack(s, text, images)

    /** A message whose send timed out has arrived: it leaves the field, so it is not sent twice; what was typed under it stays. */
    fun afterLateSend(s: ComposerState, arrived: String): ComposerState =
        if (s.text.isNotBlank() && s.text.trim() == arrived.trim()) s.copy(text = "", attachments = emptyList(), files = emptyList(), notice = null, quiet = SENT_AFTER_ALL)
        else if (arrived.isNotBlank() && s.text.startsWith(arrived + "\n\n")) s.copy(text = s.text.removePrefix(arrived + "\n\n"), notice = null, quiet = SENT_AFTER_ALL)
        else s
}

package dev.dickey.hearth.feature.chat

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.data.Resolve
import dev.dickey.hearth.data.VoiceConfig
import dev.dickey.hearth.net.LinkState
import dev.dickey.hearth.ui.components.AppHeader
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.HeaderAction
import dev.dickey.hearth.ui.components.StateBlock
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.Motion
import androidx.compose.foundation.background
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class ChatViewModel(val container: AppContainer, val id: String) : androidx.lifecycle.ViewModel() {
    val controller = container.chat(id)
    private val _composer = MutableStateFlow(ComposerState())
    val composer: StateFlow<ComposerState> = _composer.asStateFlow()
    val voice = VoiceModeController(controller, container.scope, container.recorder, container.stt, container.speech)
    val checks = dev.dickey.hearth.data.ChecksStore(container.brainApi, id, container.scope)
    /** Slider and stepper positions, table sort, the picked chart point: kept while the chat screen lives. */
    val replyState = androidx.compose.runtime.mutableStateMapOf<String, String>()
    val dictation = dev.dickey.hearth.voice.Dictation(container.scope, container.recorder, container.sttLive)
    private var dictSession: Pair<String, String>? = null      // text before and after the cursor when listening began
    private var stopping = false
    private val jobs = mutableListOf<Job>()

    init {
        controller.start()
        jobs += container.scope.launch { checks.load() }
        jobs += container.scope.launch { container.client.connected.collect { checks.load(); flushOutbox() } }
        jobs += container.scope.launch { dictation.ui.collect { onDictation(it) } }
    }

    fun text(t: String) = _composer.update { it.copy(text = t, notice = null) }
    fun notice(line: String?) = _composer.update { it.copy(notice = line) }
    fun addImage(r: Prepared) = _composer.update {
        when (r) { is Prepared.Ok -> it.copy(attachments = it.attachments + r.image, notice = null); is Prepared.Failed -> it.copy(notice = r.line) }
    }
    fun removeImage(i: Int) = _composer.update { it.copy(attachments = it.attachments.filterIndexed { n, _ -> n != i }) }
    fun setDictationAvailable(v: Boolean) = _composer.update { if (it.dictationAvailable == v) it else it.copy(dictationAvailable = v) }
    fun setMicDenied(v: Boolean) = _composer.update { if (it.micDenied == v) it else it.copy(micDenied = v, notice = if (!v && it.notice == ChatLogic.MIC_OFF) null else it.notice) }

    fun send() {
        if (_composer.value.dict != null) { container.scope.launch { finishDictation(null); sendNow() }; return }
        sendNow()
    }

    /** A choices tap or a form submit: goes out as the next user message, as if typed. */
    fun sendBlock(text: String) {
        if (!container.client.isConnected) { _composer.update { it.copy(notice = "Not connected") }; return }
        container.scope.launch { if (!controller.send(text)) _composer.update { it.copy(notice = controller.state.value.error ?: "Couldn't send") } }
    }

    private fun sendNow() {
        val s = _composer.value
        val text = s.text.trim()
        if (text.isEmpty() && s.attachments.isEmpty()) return
        val cmd = if (s.attachments.isEmpty()) SlashCommands.parse(text) else null
        if (cmd != null) { _composer.update { it.copy(text = "", notice = null) }; run(cmd); return }
        // Offline: the message waits and goes when the connection is back (photos can't wait: they stay in the field).
        if (!container.client.isConnected) {
            if (s.attachments.isNotEmpty()) { _composer.update { it.copy(notice = "Can't send photos while offline") }; return }
            _composer.update { it.copy(text = "", outbox = it.outbox + text, notice = null) }
            return
        }
        _composer.update { it.copy(text = "", attachments = emptyList(), notice = null) }
        container.scope.launch {
            if (!controller.send(text, s.attachments)) _composer.update { it.copy(text = text, attachments = s.attachments, notice = controller.state.value.error ?: "Couldn't send") }
        }
    }

    private suspend fun flushOutbox() {
        while (true) {
            val next = _composer.value.outbox.firstOrNull() ?: return
            if (!container.client.isConnected || !controller.send(next)) return
            _composer.update { it.copy(outbox = it.outbox.drop(1)) }
        }
    }

    private fun run(cmd: SlashCommand) {
        container.scope.launch {
            when (cmd) {
                SlashCommand.New -> try {
                    controller.persist(); container.sessions.startNew()          // the screen swaps to the new id; this view model is dropped with the old one
                } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; _composer.update { it.copy(notice = if (e is dev.dickey.hearth.net.LinkClosedException) "Can't start a new chat while offline" else (e.message ?: "Couldn't start a new chat")) } }
                SlashCommand.Compact -> controller.compact()?.let { line -> _composer.update { it.copy(notice = line) } }
            }
        }
    }

    fun compactNow() = run(SlashCommand.Compact)

    fun stopRun() { container.scope.launch { controller.stopRun() } }

    fun retry() {
        val last = controller.state.value.transcript.items.lastOrNull { it is UserItem } as? UserItem ?: return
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
        _composer.update { it.copy(dictating = true, dict = DictView(t.take(at), "", "", t.drop(at)), notice = null, edit = false) }
        dictation.start()
    }

    /** The dictated words were tapped: stop listening and put the cursor there. */
    fun editDictation(offset: Int) { container.scope.launch { finishDictation(offset) } }

    fun stopDictation() { container.scope.launch { finishDictation(null) } }

    fun cancelDictation() { dictation.cancel(); dictSession = null; _composer.update { it.copy(dict = null, dictating = false) } }

    private fun onDictation(u: dev.dickey.hearth.voice.DictationUi) {
        val (b, a) = dictSession ?: return
        if (stopping) return
        if (!u.active && u.state.done) { container.scope.launch { finishDictation(null) }; return }
        _composer.update { it.copy(dict = DictView(b, u.state.settled, u.state.partial, a, u.level, u.state.fallback)) }
    }

    private suspend fun finishDictation(offset: Int?) {
        val (b, a) = dictSession ?: return
        if (stopping) return
        stopping = true
        val st = dictation.stop()
        dictSession = null
        val view = DictView(b, st.settled, "", a)
        _composer.update {
            it.copy(text = view.text, dict = null, dictating = false, cursor = (offset ?: view.spokenEnd).coerceIn(0, view.text.length), cursorSeq = it.cursorSeq + 1, edit = offset != null,
                notice = st.error ?: if (st.settled.isBlank() && !st.fallback) "Couldn't hear you" else null)
        }
        stopping = false
    }

    override fun onCleared() { voice.end(); dictation.cancel(); jobs.forEach { it.cancel() }; controller.stop() }

    class Factory(private val c: AppContainer, private val id: String) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST") override fun <T : ViewModel> create(modelClass: Class<T>): T = ChatViewModel(c, id) as T
    }
}

/** Home. There is one conversation; this finds it and shows it. */
@Composable
fun ChatScreen(container: AppContainer, onOpenSettings: () -> Unit, onOpenStt: () -> Unit = onOpenSettings, onManageProfiles: () -> Unit = onOpenSettings) {
    val id by container.sessions.current.collectAsState()
    val resolve by container.sessions.resolve.collectAsState()
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { container.sessions.ensureCurrent() }
    val current = id
    if (current == null) {
        Column(Modifier.fillMaxSize()) {
            AppHeader("Hearth")
            if (resolve == Resolve.Failed) StateBlock("Couldn't reach Hearth", action = "Try again", onAction = { scope.launch { container.sessions.retry() } })
        }
    } else key(current) { ChatBody(container, current, onOpenSettings, onOpenStt, onManageProfiles) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChatBody(container: AppContainer, id: String, onOpenSettings: () -> Unit, onOpenStt: () -> Unit, onManageProfiles: () -> Unit) {
    val vm: ChatViewModel = viewModel(key = id, factory = ChatViewModel.Factory(container, id))
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val chat by vm.controller.state.collectAsState()
    val composer by vm.composer.collectAsState()
    val link by container.client.state.collectAsState()
    val voiceCfg by container.settings.voice.collectAsState(VoiceConfig())
    val stt by container.settings.stt.collectAsState(dev.dickey.hearth.data.SttConfig())
    val look by container.settings.appearance.collectAsState(dev.dickey.hearth.data.Appearance())
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var voiceOpen by remember { mutableStateOf(false) }
    LaunchedEffect(chat.transcript.running) { while (chat.transcript.running) { now = System.currentTimeMillis(); delay(1000) } }
    LaunchedEffect(stt.enabled) { vm.setDictationAvailable(stt.enabled) }
    val gone by container.library.gone.collectAsState()
    val libVersion by container.library.version.collectAsState()
    LaunchedEffect(id, libVersion, link) { if (link == LinkState.Connected) container.library.refreshGone(id) }
    val focus by container.chatFocus.collectAsState()

    val connection = when (link) {
        LinkState.Connected, LinkState.Connecting, LinkState.Idle -> null
        is LinkState.Reconnecting -> if (chat.transcript.items.isEmpty() && !chat.attached) "Offline" else "Reconnecting…"
        else -> "Offline"
    }

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) scope.launch { vm.addImage(kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { ImagePrep.prepare(ctx, uri) }) }
    }
    var pendingCursor by remember { mutableStateOf(0) }
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) { vm.setMicDenied(false); if (voiceOpen) vm.voice.start() else vm.toggleDictation(pendingCursor) }
        else { vm.setMicDenied(true); if (!voiceOpen) vm.notice(ChatLogic.MIC_OFF) }
    }
    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    fun hasMic() = ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) { if (hasMic()) vm.setMicDenied(false) }
    val reduce = look.reduceMotion || android.provider.Settings.Global.getFloat(ctx.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    val env = remember(vm, reduce, gone, focus) {
        dev.dickey.hearth.reply.ReplyEnv(
            files = container.files, checks = vm.checks, diagrams = container.diagrams, state = vm.replyState, reduceMotion = reduce,
            saveFile = { path, name -> dev.dickey.hearth.reply.saveToDownloads(ctx, container.files, path, name) },
            session = id, artifactGone = { it in gone }, focusEntry = focus, focusDone = { container.chatFocus.value = null },
            send = vm::sendBlock, blocks = dev.dickey.hearth.reply.PrefsBlockStore(ctx), devices = container.devices, cacheDir = ctx.cacheDir,
            openMaps = { uri -> runCatching { ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(uri)).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess },
        )
    }

    val ps by container.profiles.state.collectAsState()
    val accents by container.profiles.accents.collectAsState()
    val profileUi = remember(ps, accents, look.accent) {
        fun item(p: dev.dickey.hearth.model.Profile) = dev.dickey.hearth.feature.profiles.ProfileItem(p.id, p.name, androidx.compose.ui.graphics.Color((accents[p.id] ?: look.accent).value), p.topicCount)
        ps.current?.takeIf { ps.available == true }?.let { cur ->
            dev.dickey.hearth.feature.profiles.ProfileUi(item(cur), ps.profiles.filter { !it.archived }.map(::item),
                onSwitch = { pid -> container.scope.launch { container.profiles.activate(pid)?.let { container.sessions.adopt(it) } } }, onManage = onManageProfiles)
        }
    }

    // The model picker: the short name sits in the composer row; a pick switches this conversation, then offers the profile default.
    val recentKeys by container.settings.recentModels.collectAsState(emptyList())
    var modelSheet by remember { mutableStateOf(false) }
    var pickedModel by remember { mutableStateOf<dev.dickey.hearth.model.ModelInfo?>(null) }
    var madeDefault by remember { mutableStateOf(false) }
    var refreshingModels by remember { mutableStateOf(false) }
    val modelLabel = dev.dickey.hearth.feature.profiles.ModelFormat.short(chat.modelName, chat.model?.modelId)
        ?: ps.current?.model?.let { m -> dev.dickey.hearth.feature.profiles.ModelFormat.short(ps.models.firstOrNull { it.ref == m }?.name, m.modelId) }
    if (modelSheet) {
        LaunchedEffect(Unit) { if (ps.models.isEmpty()) container.profiles.loadServer(); container.profiles.loadProviders() }
        dev.dickey.hearth.feature.profiles.ModelSheet(
            models = ps.models, providerNames = ps.providers.associate { it.id to it.name }, current = chat.model ?: ps.current?.model,
            recent = recentKeys.mapNotNull { k -> k.split("|").takeIf { it.size == 2 }?.let { dev.dickey.hearth.model.ModelRef(it[0], it[1]) } },
            profileName = ps.current?.takeIf { ps.available == true }?.name, picked = pickedModel, defaulted = madeDefault,
            onPick = { m -> container.scope.launch { if (container.profiles.chooseModel(id, m.ref)) { vm.controller.modelChanged(m.ref, m.name); pickedModel = m; madeDefault = false } } },
            onMakeDefault = { val m = pickedModel; val pid = ps.current?.id; if (m != null && pid != null) container.scope.launch { madeDefault = container.profiles.makeDefault(pid, m.ref) } },
            onDismiss = { modelSheet = false; pickedModel = null; madeDefault = false; container.profiles.clearError() }, error = ps.error, refreshing = refreshingModels, onRefresh = { container.scope.launch { refreshingModels = true; container.profiles.refreshModels(); refreshingModels = false } },
        )
    }

    val actions = ChatActions(
        modelName = modelLabel, onModel = { modelSheet = true },
        profile = profileUi, onMoreEarlier = vm.controller::loadMoreEarlier,
        onText = vm::text,
        onSend = {
            if (ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            vm.send()
        },
        onStop = vm::stopRun,
        onAttach = { pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
        onRemoveAttachment = vm::removeImage,
        onVoiceMode = {
            if (composer.dict != null) vm.stopDictation()       // stops listening, keeps what was heard in the draft
            voiceOpen = true; if (voiceCfg.enabled) { if (hasMic()) vm.voice.start() else micPermission.launch(Manifest.permission.RECORD_AUDIO) }
        },
        onDictate = { cursor ->
            when {
                composer.dict != null -> vm.toggleDictation(cursor)
                !stt.enabled -> onOpenStt()
                link != LinkState.Connected -> vm.notice("Dictation needs the server")
                !hasMic() && composer.micDenied -> vm.notice(ChatLogic.MIC_OFF)
                !hasMic() -> { pendingCursor = cursor; micPermission.launch(Manifest.permission.RECORD_AUDIO) }
                else -> vm.toggleDictation(cursor)
            }
        },
        onEditDictation = vm::editDictation,
        onOpenMicSettings = { ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.fromParts("package", ctx.packageName, null))) },
        onCompact = vm::compactNow,
        onRetry = vm::retry,
        onApprove = { id, allow -> container.scope.launch { vm.controller.answerApproval(id, allow) } },
    )
    // From a home-screen widget: Live or Transcribe, once the chat is attached.
    val widgetCmd by container.chatCommand.collectAsState()
    LaunchedEffect(widgetCmd, chat.attached) {
        val cmd = widgetCmd
        if (cmd != null && chat.attached) { container.chatCommand.value = null; if (cmd == dev.dickey.hearth.widget.WidgetIntents.LIVE) actions.onVoiceMode() else actions.onDictate(0) }
    }
    // The chat stays underneath; live chat is a mode, so it slides up from the bottom over it (opaque, no fade) and back down.
    ChatContent(connection, chat, now, composer, actions, env)
    androidx.compose.animation.AnimatedVisibility(
        voiceOpen,
        enter = androidx.compose.animation.slideInVertically(Motion.enterSpec()) { it },
        exit = androidx.compose.animation.slideOutVertically(Motion.exitSpec()) { it },
    ) {
        androidx.activity.compose.BackHandler { vm.voice.end(); voiceOpen = false }
        val ui by vm.voice.ui.collectAsState()
        androidx.compose.runtime.DisposableEffect(Unit) {
            dev.dickey.hearth.notify.LiveService.start(ctx)
            container.liveEnd = { vm.voice.end(); voiceOpen = false }
            container.liveOpen.value = true
            val window = (ctx as? android.app.Activity)?.window
            window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            onDispose {
                window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                container.liveEnd = null
                container.liveOpen.value = false
                dev.dickey.hearth.notify.LiveService.stop(ctx)
            }
        }
        androidx.compose.foundation.layout.Box(Modifier.fillMaxSize().background(Hearth.colors.background)) {
            VoiceModeContent(ui, voiceCfg.enabled, vm.voice::toggleMute, { vm.voice.end(); voiceOpen = false },
                onOpenSettings = { vm.voice.end(); voiceOpen = false; onOpenSettings() }, onInterrupt = vm.voice::interrupt)
        }
    }
}

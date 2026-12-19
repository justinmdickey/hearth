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
    private var dictation: Job? = null

    init { controller.start() }

    fun text(t: String) = _composer.update { it.copy(text = t, notice = null) }
    fun addImage(r: Prepared) = _composer.update {
        when (r) { is Prepared.Ok -> it.copy(attachments = it.attachments + r.image, notice = null); is Prepared.Failed -> it.copy(notice = r.line) }
    }
    fun removeImage(i: Int) = _composer.update { it.copy(attachments = it.attachments.filterIndexed { n, _ -> n != i }) }
    fun setDictationAvailable(v: Boolean) = _composer.update { if (it.dictationAvailable == v) it else it.copy(dictationAvailable = v) }

    fun send() {
        val s = _composer.value
        val text = s.text.trim()
        if (text.isEmpty() && s.attachments.isEmpty()) return
        val cmd = if (s.attachments.isEmpty()) SlashCommands.parse(text) else null
        _composer.update { it.copy(text = "", attachments = emptyList(), notice = null) }
        if (cmd != null) { run(cmd); return }
        container.scope.launch {
            if (!controller.send(text, s.attachments)) _composer.update { it.copy(text = text, attachments = s.attachments, notice = controller.state.value.error ?: "Couldn't send") }
        }
    }

    private fun run(cmd: SlashCommand) {
        container.scope.launch {
            when (cmd) {
                SlashCommand.New -> try {
                    val old = id
                    controller.persist(); container.sessions.startNew()          // the screen swaps to the new id; this view model is dropped with the old one
                } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; _composer.update { it.copy(notice = if (e is dev.dickey.hearth.net.LinkClosedException) "Offline" else (e.message ?: "Couldn't start a new chat")) } }
                SlashCommand.Compact -> controller.compact()?.let { line -> _composer.update { it.copy(notice = line) } }
            }
        }
    }

    fun stopRun() { container.scope.launch { controller.stopRun() } }

    fun retry() {
        val last = controller.state.value.transcript.items.lastOrNull { it is UserItem } as? UserItem ?: return
        container.scope.launch { controller.send(last.text, last.images) }
    }

    /** Mic: tap to start, tap again (or a pause) to stop; the words land in the field and are never sent. */
    fun toggleDictation() {
        if (dictation?.isActive == true) { dictation?.cancel(); _composer.update { it.copy(dictating = false) }; return }
        _composer.update { it.copy(dictating = true, notice = null) }
        dictation = container.scope.launch {
            val ep = dev.dickey.hearth.voice.Endpointer(silenceMs = 2_000)
            val wav = try { container.recorder.record({}, { lv, now, start -> ep.feed(lv, now, start) }) } finally { _composer.update { it.copy(dictating = false) } }
            if (wav == null) { _composer.update { it.copy(notice = "Couldn't hear you") }; return@launch }
            try {
                val t = container.stt.transcribe(wav)
                if (t.isNotBlank()) _composer.update { it.copy(text = if (it.text.isBlank()) t else it.text.trimEnd() + " " + t) }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _composer.update { it.copy(notice = e.message ?: "Couldn't transcribe") }
            }
        }
    }

    override fun onCleared() { voice.end(); dictation?.cancel(); controller.stop() }

    class Factory(private val c: AppContainer, private val id: String) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST") override fun <T : ViewModel> create(modelClass: Class<T>): T = ChatViewModel(c, id) as T
    }
}

/** Home. There is one conversation; this finds it and shows it. */
@Composable
fun ChatScreen(container: AppContainer, onBrain: () -> Unit, onOpenSettings: () -> Unit) {
    val id by container.sessions.current.collectAsState()
    val resolve by container.sessions.resolve.collectAsState()
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { container.sessions.ensureCurrent() }
    val current = id
    if (current == null) {
        Column(Modifier.fillMaxSize()) {
            AppHeader("Hearth", actions = listOf(HeaderAction(HIcons.Arch, "Brain", onClick = onBrain)))
            if (resolve == Resolve.Failed) StateBlock("Couldn't reach Hearth", action = "Try again", onAction = { scope.launch { container.sessions.retry() } })
        }
    } else key(current) { ChatBody(container, current, onBrain, onOpenSettings) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChatBody(container: AppContainer, id: String, onBrain: () -> Unit, onOpenSettings: () -> Unit) {
    val vm: ChatViewModel = viewModel(key = id, factory = ChatViewModel.Factory(container, id))
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val chat by vm.controller.state.collectAsState()
    val composer by vm.composer.collectAsState()
    val link by container.client.state.collectAsState()
    val voiceCfg by container.settings.voice.collectAsState(VoiceConfig())
    val stt by container.settings.stt.collectAsState(dev.dickey.hearth.data.SttConfig())
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var voiceOpen by remember { mutableStateOf(false) }
    LaunchedEffect(chat.transcript.running) { while (chat.transcript.running) { now = System.currentTimeMillis(); delay(1000) } }
    LaunchedEffect(stt.enabled) { vm.setDictationAvailable(stt.enabled) }

    val connection = when (link) {
        LinkState.Connected, LinkState.Connecting, LinkState.Idle -> null
        is LinkState.Reconnecting -> if (chat.transcript.items.isEmpty() && !chat.attached) "Offline" else "Reconnecting…"
        else -> "Offline"
    }

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) scope.launch { vm.addImage(kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { ImagePrep.prepare(ctx, uri) }) }
    }
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> if (ok) { if (voiceOpen) vm.voice.start() else vm.toggleDictation() } }
    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    fun hasMic() = ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    val actions = ChatActions(
        onText = vm::text,
        onSend = {
            if (ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            vm.send()
        },
        onStop = vm::stopRun,
        onAttach = { pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
        onRemoveAttachment = vm::removeImage,
        onVoiceMode = { voiceOpen = true; if (voiceCfg.enabled) { if (hasMic()) vm.voice.start() else micPermission.launch(Manifest.permission.RECORD_AUDIO) } },
        onDictate = { if (hasMic()) vm.toggleDictation() else micPermission.launch(Manifest.permission.RECORD_AUDIO) },
        onBrain = onBrain,
        onRetry = vm::retry,
        onApprove = { id, allow -> container.scope.launch { vm.controller.answerApproval(id, allow) } },
    )
    // The chat stays underneath; live chat is a mode, so it slides up from the bottom over it (opaque, no fade) and back down.
    ChatContent(connection, chat, now, composer, actions)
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
            VoiceModeContent(ui, voiceCfg.enabled, vm.voice::toggleMute, { vm.voice.end(); voiceOpen = false }, vm.voice::toggleCaptions,
                onOpenSettings = { vm.voice.end(); voiceOpen = false; onOpenSettings() }, onInterrupt = vm.voice::interrupt)
        }
    }
}

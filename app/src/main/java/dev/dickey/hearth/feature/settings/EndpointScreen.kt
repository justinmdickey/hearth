package dev.dickey.hearth.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.data.SttConfig
import dev.dickey.hearth.data.TtsConfig
import dev.dickey.hearth.ui.components.AppHeader
import dev.dickey.hearth.ui.components.HField
import dev.dickey.hearth.ui.components.PillButton
import dev.dickey.hearth.ui.components.StatusDot
import dev.dickey.hearth.ui.components.TextAction
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import dev.dickey.hearth.voice.EndpointCheck
import kotlinx.coroutines.launch

/** What Use local puts back: the built-in model names, no key. The address is yours; this app ships no server addresses. */
object LocalDefaults {
    val stt = SttConfig(address = "", model = "whisper-1", apiKey = "")
    val tts = TtsConfig(address = "", model = "tts-1", voice = "alloy", apiKey = "")
}

/** The standard Server screen, once per speech endpoint: fields, Connect (tests what is typed, saves only if it works), Use local. */
@Composable
fun EndpointContent(
    title: String, status: Boolean?, statusLine: String, address: String, onAddress: (String) -> Unit, model: String, onModel: (String) -> Unit,
    voice: String?, onVoice: (String) -> Unit, key: String, onKey: (String) -> Unit, keySaved: Boolean,
    checking: Boolean, error: String?, onConnect: () -> Unit, onLocal: () -> Unit, onBack: () -> Unit,
) {
    val c = Hearth.colors
    Column(Modifier.fillMaxSize()) {
        AppHeader(title, onBack = onBack)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusDot(status); Text(statusLine, style = HearthType.body, color = c.textSecondary)
            }
            HField(address, onAddress, "Address", placeholder = "https://speech.example.com/v1")
            HField(model, onModel, "Model")
            if (voice != null) HField(voice, onVoice, "Voice")
            HField(key, onKey, "API key", placeholder = if (keySaved) "Saved" else "Optional", secret = true)
            Row(verticalAlignment = Alignment.CenterVertically) {
                PillButton(if (checking) "Checking…" else "Connect", onConnect, enabled = !checking && address.isNotBlank())
                TextAction("Use local", onLocal, enabled = !checking)
            }
            if (error != null) Text(error, style = HearthType.body, color = c.error)
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
fun SttScreen(container: AppContainer, onBack: () -> Unit) {
    val s = container.settings; val scope = rememberCoroutineScope()
    val saved by s.stt.collectAsState(SttConfig())
    var address by remember(saved) { mutableStateOf(saved.address) }
    var model by remember(saved) { mutableStateOf(saved.model) }
    var key by remember(saved) { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var ok by remember { mutableStateOf<Boolean?>(null) }
    fun draft() = SttConfig(address.trim(), model.trim().ifBlank { "whisper-1" }, key.ifBlank { saved.apiKey })
    EndpointContent("Speech to text", if (saved.enabled) ok else null, if (checking) "Checking…" else if (!saved.enabled) "Not set" else if (ok == true) "Connected" else "Saved",
        address, { address = it }, model, { model = it }, null, {}, key, { key = it }, saved.apiKey.isNotBlank(), checking, error,
        onConnect = { scope.launch { checking = true; error = null; error = EndpointCheck.stt(container.http, draft()); ok = error == null
            if (error == null) { val d = draft(); s.setSttAddress(d.address); s.setSttModel(d.model); s.setSttKey(d.apiKey)
                // Connecting an address is choosing it, for the profile on screen.
                if (container.voiceModels() == true) container.sttModels.choose(container.profiles.state.value.active, dev.dickey.hearth.voice.SttChoice.Own) }; checking = false } },
        onLocal = { scope.launch { val l = LocalDefaults.stt; s.setSttAddress(l.address); s.setSttModel(l.model); s.setSttKey(l.apiKey); error = null; ok = null } }, onBack = onBack)
}

@Composable
fun TtsScreen(container: AppContainer, onBack: () -> Unit) {
    val s = container.settings; val scope = rememberCoroutineScope()
    val saved by s.tts.collectAsState(TtsConfig())
    var address by remember(saved) { mutableStateOf(saved.address) }
    var model by remember(saved) { mutableStateOf(saved.model) }
    var voice by remember(saved) { mutableStateOf(saved.voice) }
    var key by remember(saved) { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var ok by remember { mutableStateOf<Boolean?>(null) }
    fun draft() = TtsConfig(address.trim(), model.trim().ifBlank { "tts-1" }, voice.trim().ifBlank { "alloy" }, key.ifBlank { saved.apiKey })
    EndpointContent("Text to speech", if (saved.enabled) ok else null, if (checking) "Checking…" else if (!saved.enabled) "Not set" else if (ok == true) "Connected" else "Saved",
        address, { address = it }, model, { model = it }, voice, { voice = it }, key, { key = it }, saved.apiKey.isNotBlank(), checking, error,
        onConnect = { scope.launch { checking = true; error = null; error = EndpointCheck.tts(container.http, draft()); ok = error == null
            if (error == null) { val d = draft(); s.setTtsAddress(d.address); s.setTtsModel(d.model); s.setTtsVoice(d.voice); s.setTtsKey(d.apiKey) }; checking = false } },
        onLocal = { scope.launch { val l = LocalDefaults.tts; s.setTtsAddress(l.address); s.setTtsModel(l.model); s.setTtsVoice(l.voice); s.setTtsKey(l.apiKey); error = null; ok = null } }, onBack = onBack)
}

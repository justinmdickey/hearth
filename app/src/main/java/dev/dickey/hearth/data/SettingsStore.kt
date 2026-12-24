package dev.dickey.hearth.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.ThemeChoice
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** Speech-to-text: any OpenAI-compatible /v1/audio/transcriptions. Off until an address is set. */
data class SttConfig(val address: String = "", val model: String = "whisper-1", val apiKey: String = "") {
    val enabled get() = address.isNotBlank()
}

/** Text-to-speech: any OpenAI-compatible /v1/audio/speech. Off until an address is set. */
data class TtsConfig(val address: String = "", val model: String = "tts-1", val voice: String = "alloy", val apiKey: String = "") {
    val enabled get() = address.isNotBlank()
}

/** Live chat needs both ears and a voice. */
data class VoiceConfig(val stt: SttConfig = SttConfig(), val tts: TtsConfig = TtsConfig()) {
    val enabled get() = stt.enabled && tts.enabled
}

data class Appearance(val theme: ThemeChoice = ThemeChoice.Dark, val accent: AccentChoice = AccentChoice.Gold, val reduceMotion: Boolean = false)

/** Typed settings over DataStore. Secrets are stored sealed. Defaults live here and nowhere else. */
class SettingsStore(private val store: DataStore<Preferences>, private val box: SecretBox) {
    private object K {
        val address = stringPreferencesKey("server_address")
        val token = stringPreferencesKey("server_token")
        val theme = stringPreferencesKey("theme")
        val accent = stringPreferencesKey("accent")
        val sttAddress = stringPreferencesKey("stt_address")
        val sttKey = stringPreferencesKey("stt_key")
        val sttModel = stringPreferencesKey("stt_model")
        val ttsAddress = stringPreferencesKey("tts_address")
        val ttsKey = stringPreferencesKey("tts_key")
        val ttsModel = stringPreferencesKey("tts_model")
        val ttsVoice = stringPreferencesKey("tts_voice")
        val current = stringPreferencesKey("current_session")
        val archived = stringPreferencesKey("archived_sessions")
        val notifyDone = booleanPreferencesKey("notify_done")
        val hidden = stringSetPreferencesKey("hidden_sessions")
        val notifyApproval = booleanPreferencesKey("notify_approval")
        val notifyAutomation = booleanPreferencesKey("notify_automation")
        val listen = booleanPreferencesKey("listen_background")
        val reduceMotion = booleanPreferencesKey("reduce_motion")
        val artifactSort = stringPreferencesKey("artifact_sort")
        val fileSort = stringPreferencesKey("file_sort")
        val profileAccents = stringPreferencesKey("profile_accents")
        val recentModels = stringPreferencesKey("recent_models")
        val targetCleared = booleanPreferencesKey("brain_target_cleared")
    }

    val server: Flow<ServerConfig?> = store.data.map { p ->
        val a = p[K.address]; val t = p[K.token]?.let(box::open)
        if (a.isNullOrBlank() || t.isNullOrBlank()) null else ServerConfig(a, t)
    }
    /** The address alone: null only after a disconnect, not when the token can't be read. */
    val serverAddress: Flow<String?> = store.data.map { it[K.address]?.ifBlank { null } }
    val appearance: Flow<Appearance> = store.data.map { Appearance(ThemeChoice.from(it[K.theme]), AccentChoice.from(it[K.accent]), it[K.reduceMotion] ?: false) }
    val stt: Flow<SttConfig> = store.data.map { p -> SttConfig(p[K.sttAddress].orEmpty(), p[K.sttModel] ?: "whisper-1", p[K.sttKey]?.let(box::open).orEmpty()) }
    val tts: Flow<TtsConfig> = store.data.map { p -> TtsConfig(p[K.ttsAddress].orEmpty(), p[K.ttsModel] ?: "tts-1", p[K.ttsVoice] ?: "alloy", p[K.ttsKey]?.let(box::open).orEmpty()) }
    val voice: Flow<VoiceConfig> = kotlinx.coroutines.flow.combine(stt, tts) { a, b -> VoiceConfig(a, b) }
    /** The one conversation. */
    val currentSession: Flow<String?> = store.data.map { it[K.current] }
    val notifyDone: Flow<Boolean> = store.data.map { it[K.notifyDone] ?: true }
    val notifyApproval: Flow<Boolean> = store.data.map { it[K.notifyApproval] ?: true }
    val notifyAutomation: Flow<Boolean> = store.data.map { it[K.notifyAutomation] ?: true }
    /** Keep the connection open with the app in the background ("Hearth is listening"). */
    val listen: Flow<Boolean> = store.data.map { it[K.listen] ?: true }
    val hidden: Flow<Set<String>> = store.data.map { it[K.hidden] ?: emptySet() }
    /** The sort of each list sticks. */
    val artifactSort: Flow<dev.dickey.hearth.model.LibSort> = store.data.map { dev.dickey.hearth.model.LibSort.fromWire(it[K.artifactSort]) }
    val fileSort: Flow<dev.dickey.hearth.model.LibSort> = store.data.map { dev.dickey.hearth.model.LibSort.fromWire(it[K.fileSort]) }
    suspend fun setArtifactSort(v: dev.dickey.hearth.model.LibSort) = store.edit { it[K.artifactSort] = v.wire }
    suspend fun setFileSort(v: dev.dickey.hearth.model.LibSort) = store.edit { it[K.fileSort] = v.wire }
    /** The accent each profile wears on this phone (the server does not store one): "id=Blue,id2=Teal". */
    /** The last models chosen, newest first, as "provider|modelId". */
    val recentModels: Flow<List<String>> = store.data.map { p -> p[K.recentModels].orEmpty().split("\n").filter { it.isNotBlank() } }
    /** Per profile (1.14): Personal keeps the original key, every other profile has its own list, so nothing from one shows in another. */
    private fun recentKey(profile: String?) = if (profile == null || profile == "personal") K.recentModels else stringPreferencesKey("recent_models.$profile")
    fun recentModelsFor(profile: String?): Flow<List<String>> = recentKey(profile).let { k -> store.data.map { p -> p[k].orEmpty().split("\n").filter { it.isNotBlank() } } }
    suspend fun addRecentModel(provider: String, modelId: String, profile: String? = null) { val key = recentKey(profile); store.edit { p -> val k = "$provider|$modelId"; p[key] = (listOf(k) + p[key].orEmpty().split("\n").filter { it.isNotBlank() && it != k }).take(5).joinToString("\n") } }
    /** The chat each profile was last on (1.14): switching back returns to it. */
    suspend fun lastChat(profile: String): String? = store.data.first()[stringPreferencesKey("last_chat.$profile")]
    suspend fun setLastChat(profile: String, id: String?) { store.edit { p -> val k = stringPreferencesKey("last_chat.$profile"); if (id == null) p.remove(k) else p[k] = id } }
    val profileAccents: Flow<Map<String, AccentChoice>> = store.data.map { p -> p[K.profileAccents].orEmpty().split(",").mapNotNull { e -> e.split("=").takeIf { it.size == 2 && it[0].isNotBlank() }?.let { it[0] to AccentChoice.from(it[1]) } }.toMap() }
    suspend fun setProfileAccent(profile: String, a: AccentChoice?) = store.edit { p ->
        val cur = p[K.profileAccents].orEmpty().split(",").filter { it.isNotBlank() && !it.startsWith("$profile=") }
        p[K.profileAccents] = (if (a == null) cur else cur + "$profile=${a.name}").joinToString(",")
    }
    /** 1.13: automations post into their own chats; a post target left by an older app must go, once. */
    suspend fun targetCleared(): Boolean = store.data.first()[K.targetCleared] == true
    suspend fun setTargetCleared() = store.edit { it[K.targetCleared] = true }
    suspend fun serverNow(): ServerConfig? = server.first()

    suspend fun saveServer(c: ServerConfig) = store.edit { it[K.address] = c.address; it[K.token] = box.seal(c.token) }
    suspend fun signOut() = store.edit { it.remove(K.address); it.remove(K.token) }
    suspend fun setTheme(t: ThemeChoice) = store.edit { it[K.theme] = t.name }
    suspend fun setReduceMotion(v: Boolean) = store.edit { it[K.reduceMotion] = v }
    suspend fun setAccent(a: AccentChoice) = store.edit { it[K.accent] = a.name }
    suspend fun setNotifyDone(v: Boolean) = store.edit { it[K.notifyDone] = v }
    suspend fun setNotifyApproval(v: Boolean) = store.edit { it[K.notifyApproval] = v }
    suspend fun setNotifyAutomation(v: Boolean) = store.edit { it[K.notifyAutomation] = v }
    suspend fun setListen(v: Boolean) = store.edit { it[K.listen] = v }
    /** What a profile dictates with (null = never chosen). Kept per profile like the recent models. */
    private fun sttChoiceKey(profile: String?) = stringPreferencesKey(if (profile == null || profile == "personal") "stt_choice" else "stt_choice.$profile")
    fun sttChoiceFor(profile: String?): Flow<dev.dickey.hearth.voice.SttChoice?> = sttChoiceKey(profile).let { k -> store.data.map { p -> dev.dickey.hearth.voice.SttChoice.unpack(p[k]) } }
    suspend fun setSttChoice(profile: String?, c: dev.dickey.hearth.voice.SttChoice) { store.edit { it[sttChoiceKey(profile)] = dev.dickey.hearth.voice.SttChoice.pack(c) } }
    /** Back to the server default, but only while [id] is still the choice. True for exactly one caller, who tells the person. */
    suspend fun dropSttChoice(profile: String?, id: String): Boolean {
        val k = sttChoiceKey(profile); var dropped = false
        store.edit { p ->
            dropped = (dev.dickey.hearth.voice.SttChoice.unpack(p[k]) as? dev.dickey.hearth.voice.SttChoice.Model)?.id == id
            if (dropped) p[k] = dev.dickey.hearth.voice.SttChoice.pack(dev.dickey.hearth.voice.SttChoice.Default)
        }
        return dropped
    }
    /** An address, its model and its key belong together: they change in one step. */
    suspend fun setStt(v: SttConfig) = store.edit {
        if (v.address.isBlank()) it.remove(K.sttAddress) else it[K.sttAddress] = v.address
        if (v.apiKey.isBlank()) it.remove(K.sttKey) else it[K.sttKey] = box.seal(v.apiKey)
        it[K.sttModel] = v.model.ifBlank { "whisper-1" }
    }
    suspend fun setTts(v: TtsConfig) = store.edit {
        if (v.address.isBlank()) it.remove(K.ttsAddress) else it[K.ttsAddress] = v.address
        if (v.apiKey.isBlank()) it.remove(K.ttsKey) else it[K.ttsKey] = box.seal(v.apiKey)
        it[K.ttsModel] = v.model.ifBlank { "tts-1" }; it[K.ttsVoice] = v.voice.ifBlank { "alloy" }
    }
    suspend fun setSttAddress(v: String) = store.edit { if (v.isBlank()) it.remove(K.sttAddress) else it[K.sttAddress] = v }
    suspend fun setSttKey(v: String) = store.edit { if (v.isBlank()) it.remove(K.sttKey) else it[K.sttKey] = box.seal(v) }
    suspend fun setSttModel(v: String) = store.edit { it[K.sttModel] = v.ifBlank { "whisper-1" } }
    suspend fun setTtsAddress(v: String) = store.edit { if (v.isBlank()) it.remove(K.ttsAddress) else it[K.ttsAddress] = v }
    suspend fun setTtsKey(v: String) = store.edit { if (v.isBlank()) it.remove(K.ttsKey) else it[K.ttsKey] = box.seal(v) }
    suspend fun setTtsModel(v: String) = store.edit { it[K.ttsModel] = v.ifBlank { "tts-1" } }
    suspend fun setTtsVoice(v: String) = store.edit { it[K.ttsVoice] = v.ifBlank { "alloy" } }
    suspend fun setCurrentSession(id: String?) = store.edit { if (id == null) it.remove(K.current) else it[K.current] = id }
    /** Conversations replaced by /new, oldest first. Their cached turns stay scrollable above the New line. */
    suspend fun archivedIds(): List<String> = store.data.first()[K.archived].orEmpty().split(",").filter { it.isNotBlank() }
    suspend fun archive(id: String) = store.edit { p -> p[K.archived] = (p[K.archived].orEmpty().split(",").filter { it.isNotBlank() && it != id } + id).takeLast(10).joinToString(",") }
    suspend fun hide(id: String) = store.edit { it[K.hidden] = (it[K.hidden] ?: emptySet()) + id }
}

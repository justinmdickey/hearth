package dev.dickey.hearth.data

import dev.dickey.hearth.net.VoiceApi
import dev.dickey.hearth.net.VoiceException
import dev.dickey.hearth.voice.SttChoice
import dev.dickey.hearth.voice.SttModelList
import dev.dickey.hearth.voice.SttModelLogic
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

/** [list] null = not read yet for [profile]. */
data class SttModelsState(val profile: String? = null, val list: SttModelList? = null, val loading: Boolean = false, val problem: String? = null)

/** The speech models of the server and which one each profile dictates with. A chosen model that is gone is let go here, and said once. */
class SttModelsRepository(private val api: VoiceApi, private val settings: SettingsStore, private val say: (String) -> Unit) {
    private val _state = MutableStateFlow(SttModelsState())
    val state: StateFlow<SttModelsState> = _state.asStateFlow()

    /** A provider that was just added for the Speech to text page, and why it could not be switched on for the profile. */
    data class Added(val name: String, val problem: String?)
    val added = MutableStateFlow<Added?>(null)

    fun choice(profile: String?): Flow<SttChoice?> = settings.sttChoiceFor(profile)
    suspend fun choose(profile: String?, c: SttChoice) = settings.setSttChoice(profile, c)

    /** [refresh]: the server asks every provider again (a pull on the page); else it answers with what it read in the last minutes. */
    suspend fun load(profile: String?, refresh: Boolean = false) {
        val p = profile ?: "personal"
        _state.update { if (it.profile == p) it.copy(loading = true, problem = null) else SttModelsState(p, loading = true) }
        try {
            val l = api.models(p, refresh)
            _state.update { if (it.profile == p) SttModelsState(p, l) else it }
            val stored = choice(p).first()
            if (stored is SttChoice.Model && SttModelLogic.gone(stored, l)) letGo(p, stored)
            else SttModelLogic.moved(stored, l)?.let { choose(p, it) }
        } catch (e: VoiceException) { _state.update { if (it.profile == p) it.copy(loading = false, problem = e.message) else it } }
    }

    /** [m] can't be used any more: back to the server default. Two that notice at once say it once. */
    suspend fun letGo(profile: String?, m: SttChoice.Model) { if (settings.dropSttChoice(profile, m.id)) say(SttModelLogic.goneLine(m)) }
}

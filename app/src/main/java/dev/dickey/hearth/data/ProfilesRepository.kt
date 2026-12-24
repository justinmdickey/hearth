package dev.dickey.hearth.data

import dev.dickey.hearth.model.*
import dev.dickey.hearth.net.ProfileException
import dev.dickey.hearth.net.ProfilesApi
import dev.dickey.hearth.ui.theme.AccentChoice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put

/** What the app knows about profiles. [available] is null until the server answered, false on a server without profiles (the app then keeps its one conversation). */
data class ProfilesState(
    val profiles: List<Profile> = emptyList(), val active: String? = null, val activeTopic: String? = null, val available: Boolean? = null,
    val engines: List<EngineInfo> = emptyList(), val models: List<ModelInfo> = emptyList(), val info: ServerInfo? = null, val error: String? = null, val providers: List<ProviderInfo> = emptyList(),
    /** 1.15: `/api/models?profile=` by profile id, as the server answered it (an older server sends every model). */
    val profileModels: Map<String, List<ModelInfo>> = emptyMap(),
) {
    val current: Profile? get() = profiles.firstOrNull { it.id == active } ?: profiles.firstOrNull()
}

class ProfilesRepository(private val api: ProfilesApi, private val settings: SettingsStore, private val scope: CoroutineScope) : TopicGateway {
    private val _state = MutableStateFlow(ProfilesState())
    val state: StateFlow<ProfilesState> = _state.asStateFlow()

    /** The accent the person picked for each profile on this phone. */
    val accents: StateFlow<Map<String, AccentChoice>> = settings.profileAccents.stateIn(scope, SharingStarted.Eagerly, emptyMap())

    /** The accent to wear now: the active profile's own, else the app-wide one. */
    fun accentFor(state: ProfilesState, accents: Map<String, AccentChoice>, appWide: AccentChoice): AccentChoice =
        if (state.available == true) state.current?.let { p -> accents[p.id] ?: ProfileAccents.defaultFor(p, appWide) } ?: appWide else appWide

    /** Returns false when the server can't be reached or has no profiles. */
    suspend fun refresh(): Boolean = try {
        val l = api.list()
        _state.update { it.copy(profiles = l.profiles, active = l.active, activeTopic = l.activeTopic, available = true, error = null) }
        true
    } catch (e: ProfileException) {
        _state.update { it.copy(available = if (e.unsupported) false else it.available, error = if (e.unsupported || e.offline) null else e.message) }
        false
    }

    override suspend fun newTopic(): String? {
        val s = _state.value.takeIf { it.available == true } ?: run { if (!refresh()) return null; _state.value }
        val id = s.active ?: return null
        return try { api.newTopic(id).also { refresh() } } catch (e: ProfileException) { _state.update { it.copy(error = e.message) }; null }
    }

    override suspend fun target(saved: String?): String? {
        if (!refresh()) return null
        val s = _state.value
        val active = s.active ?: return null
        val topic = s.activeTopic ?: return null
        if (saved == null) return topic
        val topics = try { api.topics(active) } catch (e: ProfileException) { return null }
        // An empty list is not proof the saved conversation is elsewhere (test and hidden ones are left out): keep it.
        return if (topics.isEmpty() || topics.any { it.sessionId == saved }) null else topic
    }

    /** 1.14: become [id] (like switching accounts). No conversation is made here; the caller opens the profile's last chat or the empty new chat. */
    suspend fun switchTo(id: String): Boolean = try { api.setActive(id); refresh() } catch (e: ProfileException) { _state.update { it.copy(error = e.message) }; false }

    /** Make [id] the active profile. Returns the conversation to open (its newest topic, or a fresh one), or null on failure. */
    suspend fun activate(id: String): String? = try {
        api.setActive(id); refresh()
        _state.value.activeTopic ?: api.newTopic(id).also { refresh() }
    } catch (e: ProfileException) { _state.update { it.copy(error = e.message) }; null }

    suspend fun patch(id: String, patch: JsonObject): Boolean = try {
        val p = api.patch(id, patch)
        _state.update { s -> s.copy(profiles = s.profiles.map { if (it.id == id) p.copy(activeTopic = it.activeTopic) else it }, error = null) }
        true
    } catch (e: ProfileException) { _state.update { it.copy(error = e.message) }; false }

    /** Hearth's own engine, or Claude Code (the server answers 409 engine_unavailable when it is not set up; that message lands in [ProfilesState.error]). The model follows the engine: its list is different. */
    suspend fun setEngine(id: String, engine: String, claudeModel: String = ProfileEngines.CLAUDE_MODELS.first().id): Boolean = patch(id, kotlinx.serialization.json.buildJsonObject {
        if (engine == ProfileEngines.CLAUDE) { put("engine", engine); put("model", kotlinx.serialization.json.buildJsonObject { put("provider", ProfileEngines.CLAUDE); put("modelId", claudeModel) }) }
        else { put("engine", engine); put("model", kotlinx.serialization.json.JsonNull) }
    }).also { ok ->
        // The engine's model list is a different one: forget the old answer and ask again (1.15).
        if (ok) { _state.update { it.copy(profileModels = it.profileModels - id) }; loadModelsFor(id) }
    }

    suspend fun create(name: String, template: String?): Profile? = try { api.create(name, template).also { refresh() } } catch (e: ProfileException) { _state.update { it.copy(error = e.message) }; null }
    suspend fun archive(id: String): Boolean = try { api.archive(id); refresh(); true } catch (e: ProfileException) { _state.update { it.copy(error = e.message) }; false }
    fun clearError() = _state.update { it.copy(error = null) }

    suspend fun loadServer() {
        runCatching { _state.update { it.copy(engines = api.engines()) } }
        runCatching { _state.update { it.copy(models = api.models()) } }
        runCatching { _state.update { it.copy(info = api.serverInfo()) } }
    }
    /**
     * 1.15: the models valid for [profile]'s engine (`/api/models?profile=`), or for [chat] alone when the chat's profile is not
     * known here (the server then resolves it from the chat). Quiet on failure: the picker falls back to the full list.
     */
    suspend fun loadModelsFor(profile: String?, chat: String? = null) {
        val key = modelKey(profile, chat) ?: return
        runCatching { api.models(profile = profile, chat = chat?.takeIf { it.isNotEmpty() }) }.onSuccess { m -> _state.update { it.copy(profileModels = it.profileModels + (key to m)) } }
    }

    /** 1.29: every model of every provider for [profile] (or [chat]), each saying whether it may be used (`?allowed=1`). Quiet on failure. */
    suspend fun loadAllowed(profile: String?, chat: String? = null) {
        val key = modelKey(profile, chat) ?: return
        runCatching { api.models(profile = profile.takeIf { chat.isNullOrEmpty() }, chat = chat?.takeIf { it.isNotEmpty() }, allowed = true) }.onSuccess { m -> _state.update { it.copy(profileModels = it.profileModels + ("allowed:$key" to m)) } }
    }
    /** A switch moved: every "what may be used" list is out of date. */
    fun forgetAllowed() = _state.update { it.copy(profileModels = it.profileModels.filterKeys { k -> !k.startsWith("allowed:") }) }
    fun allowedFor(state: ProfilesState, profile: String?, chat: String? = null): List<ModelInfo>? = modelKey(profile, chat)?.let { state.profileModels["allowed:$it"] }

    /** The picker's list for [profile] (or [chat] when the profile is unknown) on [engine]: see [dev.dickey.hearth.feature.chat.ModelLogic.forProfile]. */
    fun modelsFor(state: ProfilesState, profile: Profile?, chat: String? = null, engine: String? = profile?.engine): List<ModelInfo> =
        dev.dickey.hearth.feature.chat.ModelLogic.forProfile(engine, modelKey(profile?.id, chat)?.let { state.profileModels[it] }, state.models)

    companion object {
        /** Where a model list is kept: the profile id, else `chat:<id>` for a chat whose profile is not known here. */
        fun modelKey(profile: String?, chat: String?): String? = profile?.takeIf { it.isNotEmpty() } ?: chat?.takeIf { it.isNotEmpty() }?.let { "chat:$it" }
    }

    /** Ask the server to fetch every provider's list now (the picker's pull to refresh). False when it could not. */
    suspend fun refreshModels(): Boolean = try { val m = api.refreshModels(); _state.update { it.copy(models = m) }; loadProviders(); true } catch (e: ProfileException) { _state.update { it.copy(error = e.message) }; false }

    /** Profiles whose default model comes from [providerId]: the ones a delete would leave without a working default. */
    fun profilesUsing(providerId: String): List<String> = _state.value.profiles.filter { !it.archived && it.model?.provider == providerId }.map { it.name }

    suspend fun addProvider(name: String, baseUrl: String, apiKey: String?): ProviderInfo? = try {
        api.createProvider(name.trim(), baseUrl.trim(), apiKey?.trim()).also { loadProviders(); runCatching { _state.update { s -> s.copy(models = api.models()) } } }
    } catch (e: ProfileException) { _state.update { it.copy(error = e.message) }; null }

    /**
     * 1.29: add a provider and say plainly when it cannot be used. The server keeps a provider even when its key is refused or
     * nothing answers at its address; that one is taken off again, so "nothing was added" is true and what was typed can be fixed.
     */
    suspend fun addProviderChecked(name: String, baseUrl: String, apiKey: String?): dev.dickey.hearth.feature.profiles.ProviderAdded = try {
        val p = api.createProvider(name.trim(), baseUrl.trim(), apiKey?.trim())
        val how = dev.dickey.hearth.feature.profiles.ProviderAddLogic.outcome(p)
        val removed = how == dev.dickey.hearth.feature.profiles.ProviderAddLogic.Outcome.Added || runCatching { api.deleteProvider(p.id) }.isSuccess
        loadProviders(); runCatching { _state.update { s -> s.copy(models = api.models()) } }
        dev.dickey.hearth.feature.profiles.ProviderAdded(how, dev.dickey.hearth.feature.profiles.ProviderAddLogic.line(how, name.trim(), apiKey.isNullOrBlank(), removed), kept = !removed, provider = p)
    } catch (e: ProfileException) {
        dev.dickey.hearth.feature.profiles.ProviderAdded(dev.dickey.hearth.feature.profiles.ProviderAddLogic.Outcome.Failed, if (e.offline) "Can't reach the server. Nothing was added. Try again." else (e.message ?: "Couldn't add it. Try again."))
    }

    suspend fun deleteProvider(id: String): Boolean = try {
        api.deleteProvider(id); loadProviders(); runCatching { _state.update { s -> s.copy(models = api.models()) } }; true
    } catch (e: ProfileException) { _state.update { it.copy(error = e.message) }; false }

    suspend fun loadProviders() { runCatching { _state.update { it.copy(providers = api.providers()) } }.onFailure { e -> _state.update { it.copy(error = (e as? ProfileException)?.message) } } }
    /** Save a key or the switch. A new key or switch can change the model list, so that is read again. The key is not kept anywhere on the phone. */
    suspend fun setProvider(id: String, apiKey: String? = null, enabled: Boolean? = null, name: String? = null, baseUrl: String? = null): Boolean = try {
        val p = api.putProvider(id, apiKey, enabled, name, baseUrl)
        _state.update { s -> s.copy(providers = s.providers.map { if (it.id == id) p else it }) }
        runCatching { _state.update { it.copy(models = api.models()) } }; true
    } catch (e: ProfileException) { _state.update { it.copy(error = e.message) }; false }

    /** Switch this conversation's model (from its next turn on) and remember it as recent. */
    suspend fun chooseModel(sessionId: String, m: ModelRef): Boolean = try {
        api.setSessionModel(sessionId, m.provider, m.modelId); settings.addRecentModel(m.provider, m.modelId, _state.value.active); true
    } catch (e: ProfileException) { _state.update { it.copy(error = e.message) }; false }

    /** Make [m] the profile's default model. */
    suspend fun makeDefault(profileId: String, m: ModelRef): Boolean = patch(profileId, kotlinx.serialization.json.buildJsonObject { put("model", kotlinx.serialization.json.buildJsonObject { put("provider", m.provider); put("modelId", m.modelId) }) })

    /** Earlier topics of the profile, oldest first, each with its entries; [before] pages further back. */
    suspend fun timeline(before: String?, limit: Int = 3): TimelinePage? = try {
        val id = _state.value.active ?: return null
        api.timeline(id, limit, before).let { it.copy(topics = it.topics.sortedBy { t -> t.startedAt }) }
    } catch (e: ProfileException) { null }

    suspend fun setAccent(profile: String, a: AccentChoice?) = settings.setProfileAccent(profile, a)
}

/** The two engines a profile can run on, and the models the server offers for Claude Code. */
object ProfileEngines {
    const val HEARTH = "durable"
    const val CLAUDE = "claude-code"
    val CLAUDE_MODELS = listOf("opus", "sonnet", "haiku", "fable").map { ModelInfo(it, it.replaceFirstChar { c -> c.uppercase() }, CLAUDE, null) }
}

/** The colour each profile wears unless the person picked another on this phone: Personal keeps the app accent, Work is blue, Homelab green, the rest a stable pick from the id. */
object ProfileAccents {
    private val palette = listOf(AccentChoice.Teal, AccentChoice.Purple, AccentChoice.Pink, AccentChoice.Orange, AccentChoice.Red)
    fun defaultFor(p: Profile, appWide: AccentChoice): AccentChoice = when {
        p.id == "personal" || p.template == "personal" -> appWide
        p.id == "work" || p.template == "work" -> AccentChoice.Blue
        p.id == "homelab" || p.template == "homelab" -> AccentChoice.Green
        else -> forId(p.id)
    }
    fun forId(id: String): AccentChoice = palette[Math.floorMod(id.fold(7) { h, ch -> h * 31 + ch.code }, palette.size)]
}

object ProfileRouting {
    /** The profile to switch to before opening a chat (notification, widget, link), or null when it is already the active one or unknown. */
    fun switchTarget(chatProfile: String?, active: String?): String? = chatProfile?.takeIf { active != null && it != active }
}

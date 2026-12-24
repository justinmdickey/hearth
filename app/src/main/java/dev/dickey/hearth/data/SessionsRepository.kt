package dev.dickey.hearth.data

import dev.dickey.hearth.model.HelloInfo
import dev.dickey.hearth.model.SessionInfo
import dev.dickey.hearth.net.Frame
import dev.dickey.hearth.net.HJson
import dev.dickey.hearth.net.PiHostClient
import dev.dickey.hearth.net.arr
import dev.dickey.hearth.net.str
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put

/** A run changed state: drives finish notifications. */
data class RunChange(val sessionId: String, val status: String)

/** Always asked for explicitly, never left to the server default. */
const val THINKING = "high"

/** Where the conversation starts: the assistant home when the server names one, else the first workspace. */
object NewSessionPolicy {
    fun fields(h: HelloInfo?): Map<String, String> = buildMap {
        val cwd = h?.assistantDir ?: h?.workspaces?.firstOrNull()
        if (cwd != null) put("cwd", cwd)
        if (h?.durableSessions == true) put("engine", "durable")
        put("thinkingLevel", THINKING)
    }
}

/** What the profiles layer gives the conversation list: a new topic, and which conversation to be on. Null/false = not available (older server): the app keeps its own single conversation. */
interface TopicGateway {
    /** `/new` for the active profile: the id of the fresh conversation, or null when profiles are not available. */
    suspend fun newTopic(): String?
    /** The conversation to be on when [saved] is not a topic of the active profile (the server's active topic), else null. */
    suspend fun target(saved: String?): String?
}

/** Where the app stands on finding its one conversation. */
sealed interface Resolve { data object Loading : Resolve; data object Ready : Resolve; data object Failed : Resolve }

/**
 * Hearth is one persistent conversation. This keeps its id (the server is the source of truth, the id is remembered here),
 * starts a fresh one on /new and hides ("archives") the old one on this phone: durable sessions refuse sessions.delete.
 */
class SessionsRepository(
    private val client: PiHostClient,
    private val settings: SettingsStore,
    private val scope: CoroutineScope,
    /** Tells the server which conversation automations post into. Called with the current id after connect, /new and /clear. */
    private val onTarget: suspend (String) -> Unit = {},
) {
    /** Set once by the container: the profiles repository. */
    @Volatile var topics: TopicGateway? = null
    private val all = MutableStateFlow<List<SessionInfo>>(emptyList())
    val sessions: StateFlow<List<SessionInfo>> = all.asStateFlow()
    private val _resolve = MutableStateFlow<Resolve>(Resolve.Loading)
    val resolve: StateFlow<Resolve> = _resolve.asStateFlow()
    private val _runs = MutableSharedFlow<RunChange>(extraBufferCapacity = 64)
    val runChanges: SharedFlow<RunChange> = _runs.asSharedFlow()
    private val _startedAt = MutableStateFlow<Map<String, Long>>(emptyMap())
    val startedAt: StateFlow<Map<String, Long>> = _startedAt.asStateFlow()
    /** The conversation on screen; it never needs a finish notification. */
    val open = MutableStateFlow<String?>(null)
    /**
     * How many chats that follow the server hold each session. A chat stays alive behind the one on screen, and a chat opened again
     * may start before the old one has ended, so what is on screen does not say who still needs the server's events: only this does.
     */
    private val holds = HashMap<String, Int>()
    fun hold(id: String) = synchronized(holds) { holds[id] = (holds[id] ?: 0) + 1 }
    fun release(id: String) = synchronized(holds) { val n = (holds[id] ?: 0) - 1; if (n > 0) holds[id] = n else holds.remove(id) }
    /** Nobody may detach a session that is held. Ask it under the session's attach lock ([PiHostClient.detachUnless]). */
    fun isHeld(id: String): Boolean = synchronized(holds) { id in holds }
    val current: StateFlow<String?> = settings.currentSession.stateIn(scope, SharingStarted.Eagerly, null)
    /** False until the saved current chat has been read, so the screen does not flash the empty new chat. */
    val currentLoaded: StateFlow<Boolean> = settings.currentSession.map { true }.stateIn(scope, SharingStarted.Eagerly, false)
    private val lock = Mutex()
    /** Conversations this process created: the server list may not show them yet, so they must not be replaced. */
    private val created = mutableSetOf<String>()

    // ---- 1.13: separate chats. No session exists until the first message is sent. ----

    /** The empty new chat: nothing is open. The first send creates the session ([createChat]). */
    suspend fun blank() { blanks.value += 1; settings.setCurrentSession(null); open.value = null }
    /** Counts the times the empty new chat was asked for, so a "new chat in this project" is forgotten by the next plain New chat. */
    val blanks = MutableStateFlow(0)

    /** Open a chat from the drawer, a search result, a widget or a notification. Nothing is archived or hidden. */
    suspend fun openChat(id: String) = lock.withLock { settings.setCurrentSession(id); created += id; Unit }

    init {
        // Listening before this returns: a connection that completes right now is not missed.
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { client.connected.collect { scope.launch { refresh(); ensureCurrent() } } }
        client.frames.onEach { onFrame(it) }.launchIn(scope)
    }

    private fun onFrame(f: Frame) {
        when (f.type) {
            "sessions.changed" -> scope.launch { refresh() }
            "sessions.status" -> {
                val id = f.sessionId ?: return
                val status = f.raw.str("status") ?: return
                val running = (f.raw["running"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull()
                all.update { l -> l.map { if (it.id == id) it.copy(status = status, running = running ?: it.running) else it } }
                _startedAt.update { m -> if (status == "streaming") (if (id in m) m else m + (id to System.currentTimeMillis())) else m - id }
                _runs.tryEmit(RunChange(id, status))
            }
        }
    }

    /** Returns false when the server could not be reached. */
    suspend fun refresh(): Boolean = try {
        val data = client.request("sessions.list")
        all.value = data.arr("sessions")?.mapNotNull { runCatching { HJson.decodeFromJsonElement(SessionInfo.serializer(), it) }.getOrNull() } ?: emptyList()
        true
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        false
    }

    /**
     * The id of the one conversation. Keeps the remembered id while the server still lists it; otherwise (first run, or it was
     * removed on the server) starts a new one. Offline with a remembered id, it returns that id so the cached transcript opens.
     */
    suspend fun ensureCurrent(): String? = lock.withLock {
        val id = resolveCurrent()
        // Inside the lock so two racing calls cannot leave the server pointing at the older conversation.
        if (id != null && client.isConnected) runCatching { onTarget(id) }
        id
    }

    private suspend fun resolveCurrent(): String? {
        val saved = settings.currentSession.first()
        // 1.13: separate chats. With none open, the empty new chat stays; the server's active profile topic never takes over a chat.
        if (saved == null) { _resolve.value = Resolve.Ready; return null }
        val listed = all.value
        // An update, a slow first list or a server-side filter can leave the remembered conversation out of the list. That is never
        // a reason to switch: ask the server about that one conversation, and only replace it when the server says it is gone.
        if (saved != null && client.isConnected && listed.none { it.id == saved } && saved !in created) {
            when (probe(saved)) { Probe.Exists, Probe.Unknown -> { created += saved; _resolve.value = Resolve.Ready; return saved }; Probe.Gone -> settings.archive(saved) }
        }
        return when {
            saved != null && (listed.isEmpty() && !client.isConnected || listed.any { it.id == saved } || saved in created) -> { _resolve.value = Resolve.Ready; saved }
            !client.isConnected -> { _resolve.value = if (saved != null) Resolve.Ready else Resolve.Failed; saved }
            else -> try { create(null).also { _resolve.value = Resolve.Ready } } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _resolve.value = if (saved != null) Resolve.Ready else Resolve.Failed; saved
            }
        }
    }

    enum class Probe { Exists, Gone, Unknown }

    /** Is this conversation still there? Only a clear not_found says Gone; any other trouble says Unknown (and the id is kept). */
    private suspend fun probe(id: String): Probe = try {
        client.request("sessions.attach", id)       // the saved one is the current one: it stays attached (never detach it)
        Probe.Exists
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        if ((e as? dev.dickey.hearth.net.ProtocolException)?.code == "not_found") Probe.Gone else Probe.Unknown
    }

    private suspend fun create(archive: String?): String {
        topics?.let { g ->
            val id = runCatching { g.newTopic() }.getOrNull()
            if (id != null) { settings.setCurrentSession(id); created += id; return id }
        }
        val fields = NewSessionPolicy.fields(client.hello.value)
        val data = client.request("sessions.create") { fields.forEach { (k, v) -> put(k, v) } }
        val s = HJson.decodeFromJsonElement(SessionInfo.serializer(), data["session"] ?: throw IllegalStateException("no session"))
        all.update { listOf(s) + it.filter { o -> o.id != s.id } }
        if (archive != null) { settings.hide(archive); settings.archive(archive) }
        settings.setCurrentSession(s.id)
        created += s.id
        return s.id
    }

    /** /new: a fresh durable session; the old one is archived (hidden) here. */
    suspend fun startNew(): String = lock.withLock { create(settings.currentSession.first()).also { runCatching { onTarget(it) } } }

    /** Be on this conversation (a profile's topic): nothing is archived or hidden, it just becomes the open one. */
    suspend fun adopt(id: String) = lock.withLock {
        settings.setCurrentSession(id); created += id
        runCatching { onTarget(id) }
    }

    /** Reopen an earlier conversation. The one on screen is kept in the earlier list. */
    suspend fun switchTo(id: String) = lock.withLock {
        settings.currentSession.first()?.takeIf { it != id }?.let { settings.archive(it) }
        settings.setCurrentSession(id)
        created += id
        runCatching { onTarget(id) }
    }

    /** Earlier conversations, newest first: everything the server lists except the current one and test/e2e ones. */
    fun earlier(): List<SessionInfo> {
        val cur = current.value
        return all.value.filter { it.id != cur && (!it.title.isNullOrBlank() || !it.name.isNullOrBlank() || it.firstMessage.isNotBlank() || it.messageCount > 0) && !isTestName(it.name) }.sortedByDescending { it.modified.orEmpty() }.take(60)
    }

    suspend fun archived(): List<String> = settings.archivedIds()

    companion object {
        fun isTestName(n: String?): Boolean = n != null && (n.startsWith("test-") || n.startsWith("e2e-") || n == "test" || n == "e2e")
    }

    suspend fun retry() { _resolve.value = Resolve.Loading; refresh(); ensureCurrent() }

    fun isRunning(id: String) = all.value.firstOrNull { it.id == id }?.status.let { it == "streaming" || it == "needs_input" }
    fun info(id: String): SessionInfo? = all.value.firstOrNull { it.id == id }
}

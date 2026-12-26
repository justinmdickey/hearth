package dev.dickey.hearth

import android.app.Application
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.dickey.hearth.data.AccessRepository
import dev.dickey.hearth.data.BrainCodecs
import dev.dickey.hearth.data.ChangesRepository
import dev.dickey.hearth.data.KeystoreSecretBox
import dev.dickey.hearth.data.ServerAutomationsRepository
import dev.dickey.hearth.data.ServerBrainRepository
import dev.dickey.hearth.data.ServerKnowledgeRepository
import dev.dickey.hearth.data.ServerMemoryRepository
import dev.dickey.hearth.data.ServerSkillsRepository
import dev.dickey.hearth.data.SessionsRepository
import dev.dickey.hearth.data.SettingsStore
import dev.dickey.hearth.data.TranscriptCache
import dev.dickey.hearth.feature.chat.ChatController
import dev.dickey.hearth.net.BrainApi
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.str
import dev.dickey.hearth.net.PiHostClient
import dev.dickey.hearth.notify.Notifier
import dev.dickey.hearth.notify.RunWatcher
import dev.dickey.hearth.voice.Recorder
import dev.dickey.hearth.voice.RemoteSpeech
import dev.dickey.hearth.voice.RemoteStt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import dev.dickey.hearth.update.GitHubUpdateSource
import dev.dickey.hearth.update.PackageInstallerApkInstaller
import dev.dickey.hearth.update.UpdateManager
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

/** Hand-built singletons. No DI framework. */
class AppContainer(val app: Application, box: dev.dickey.hearth.data.SecretBox = KeystoreSecretBox()) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val visible = MutableStateFlow(false)
    /** The artifact or file open in the viewer. */
    val viewing = MutableStateFlow<dev.dickey.hearth.model.LibraryRef?>(null)
    /** Show in chat: the message to land on. Cleared once the chat has scrolled there. */
    val chatFocus = MutableStateFlow<dev.dickey.hearth.feature.chat.ChatLink?>(null)
    /** Handed over by another app and waiting for the person to choose a chat; then, with that chat ("" for the new one), waiting for its message box. */
    val shared = MutableStateFlow<dev.dickey.hearth.feature.share.Shared?>(null)
    val shareFor = MutableStateFlow<Pair<String, dev.dickey.hearth.feature.share.Shared>?>(null)
    /** Open [chat] (null: a new one) of [profile] with [s] in its message box. False when the profile could not be switched; the share then still waits. */
    suspend fun shareTo(profile: String?, chat: String?, s: dev.dickey.hearth.feature.share.Shared): Boolean {
        if (profile != null && profile != profiles.state.value.active && !switchProfile(profile)) return false
        shareFor.value = chat.orEmpty() to s
        if (chat == null) sessions.blank() else sessions.openChat(chat)
        shared.value = null
        return true
    }
    /** A message the project page wants a chat to send ("Fix the checks"). */
    val chatAsk = MutableStateFlow<dev.dickey.hearth.feature.projects.ChatAsk?>(null)
    /** Live chat is open: keep the socket up even with the screen locked. */
    val liveOpen = MutableStateFlow(false)
    /** The one live chat that may listen. */
    val liveHold = dev.dickey.hearth.feature.chat.LiveHold(scope) { liveOpen.value = false; dev.dickey.hearth.notify.LiveService.stop(app) }

    val http: OkHttpClient = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS)
        .connectTimeout(10, TimeUnit.SECONDS).build()

    val settings = SettingsStore(
        PreferenceDataStoreFactory.create(scope = scope) { File(app.filesDir, "datastore/settings.preferences_pb") },
        box,
    )
    /**
     * For web requests. [http] never times out a read because the socket to the server stays open for hours; a web request on
     * it would wait for ever on a server that took the request and went quiet. Here a silent half minute is a failure the
     * screen can say.
     */
    val web: OkHttpClient = http.newBuilder().readTimeout(30, TimeUnit.SECONDS).pingInterval(0, TimeUnit.SECONDS).build()
    val client = PiHostClient(http, scope)
    /** Debug builds have another application id, so a release APK could not update them: the updater is off there. */
    val updates = UpdateManager(
        GitHubUpdateSource(http.newBuilder().readTimeout(30, TimeUnit.SECONDS).pingInterval(0, TimeUnit.SECONDS).build()),
        PackageInstallerApkInstaller(app), BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE, app.cacheDir, scope, enabled = !BuildConfig.DEBUG,
    )
    /** The profile every list is asked for (1.14): the active one. Null until the server answered = the server's default (Personal). */
    private val activeProfile: () -> String? = { profiles.state.value.active }
    val brainApi = BrainApi(web, activeProfile) { settings.serverNow() }
    val files = dev.dickey.hearth.net.FilesApi(web) { settings.serverNow() }
    val devices = dev.dickey.hearth.net.DevicesApi(web) { settings.serverNow() }
    val libraryApi = dev.dickey.hearth.net.LibraryApi(web, activeProfile) { settings.serverNow() }
    val library = dev.dickey.hearth.data.LibraryRepository(libraryApi, scope, File(app.filesDir, "library"), settings)
    val thumbs = dev.dickey.hearth.feature.library.Thumbs(libraryApi)
    val artifactThumbs by lazy { dev.dickey.hearth.feature.library.ArtifactThumbs(app, libraryApi) }
    val diagrams = dev.dickey.hearth.reply.MermaidRenderer(app)
    /** Dictation recordings that have no text yet. */
    val recordings = dev.dickey.hearth.voice.Recordings(File(app.noBackupFilesDir, "recordings"))
    private fun live(model: String?) = dev.dickey.hearth.voice.WsSttConnector(http, model) { settings.serverNow() }
    private fun recorded(profile: String?, m: dev.dickey.hearth.voice.SttChoice.Model) =
        dev.dickey.hearth.voice.ServerStt(http, profile ?: "personal", m.id, { settings.serverNow() }) { sttModels.load(profile) }
    /** 1.32: the server's speech models and what each profile dictates with. */
    val sttModels = dev.dickey.hearth.data.SttModelsRepository(dev.dickey.hearth.net.VoiceApi(web) { settings.serverNow() }, settings) { line -> snacks.tryEmit(dev.dickey.hearth.feature.shell.Snack(line)) }
    /** Does the server take a speech model? Null = it has not said yet. */
    fun voiceModels(): Boolean? = projects.state.value.let { s -> if (s.features.voiceModels) true else if (s.loaded && !s.saved) false else null }
    private suspend fun sttChoice(profile: String?) = dev.dickey.hearth.voice.SttModelLogic.effective(voiceModels(), settings.sttChoiceFor(profile).first(), settings.stt.first().enabled,
        projects.state.value.let { s -> if (s.features.voiceTranscribe) true else if (s.loaded && !s.saved) false else null })
    /** Dictation in [chat], of a profile: the model it chose, its own address, or the server's default. */
    fun sttFor(chat: String, profile: () -> String?): dev.dickey.hearth.voice.SttConnector = dev.dickey.hearth.voice.ChosenSttConnector(
        choice = { sttChoice(profile()) },
        choosing = { voiceModels() == true },
        own = { dev.dickey.hearth.voice.BatchSttConnector(scope, stt) { recordings.start(chat) }.open() },
        live = { m -> live(m).open() },
        recording = { m -> dev.dickey.hearth.voice.BatchSttConnector(scope, recorded(profile(), m), dev.dickey.hearth.voice.ServerStt.MAX_BYTES) { recordings.start(chat) }.open() },
        onGone = { m -> sttModels.letGo(profile(), m) },
    )
    /** What writes down a finished recording for a profile: a spoken turn of live chat, or a dictation that is tried again. */
    fun sttOf(profile: () -> String?): dev.dickey.hearth.voice.SpeechToText = dev.dickey.hearth.voice.ChosenStt {
        val c = sttChoice(profile())
        when {
            c is dev.dickey.hearth.voice.SttChoice.Model && !c.live -> recorded(profile(), c)
            c == dev.dickey.hearth.voice.SttChoice.Own -> stt
            else -> dev.dickey.hearth.voice.SocketStt(live((c as? dev.dickey.hearth.voice.SttChoice.Model)?.id))
        }
    }
    /** A provider was added from the Speech to text page: it is on for the profile the page is for, and its models are read. */
    suspend fun addedForSpeech(p: dev.dickey.hearth.model.ProviderInfo) {
        val who = profiles.state.value.active ?: "personal"
        val refused = projects.state.value.features.profileAccess && providerAccess.set(who, p.id, true) == null
        sttModels.load(who)
        sttModels.added.value = dev.dickey.hearth.data.SttModelsRepository.Added(p.name, if (refused) providerAccess.state.value[who]?.problem else null)
    }
    /** The last words of a dictation whose chat was left before they came. */
    val lateWords = dev.dickey.hearth.feature.chat.LateWords { chat, change ->
        composerCarry.computeIfPresent(chat) { _, was -> was.copy(text = change(was.text)) }
        composerDisk.load(chat).let { k -> composerDisk.save(chat, change(k.text), k.outbox, k.ids, k.failed) }
    }
    val sessions = SessionsRepository(client, settings, scope)
    val profilesApi = dev.dickey.hearth.net.ProfilesApi(web) { settings.serverNow() }
    val profiles = dev.dickey.hearth.data.ProfilesRepository(profilesApi, settings, scope).also { sessions.topics = it }
    /** 1.15: slash commands per profile and the usage/status panels. */
    val commands = dev.dickey.hearth.data.CommandsRepository(profilesApi)
    val transcripts = TranscriptCache(File(app.filesDir, "transcripts"))
    /** The list of chats: what the drawer shows, pins, unread marks, delete with Undo, search. */
    /** Files on their way to the server for a message. */
    val uploads = dev.dickey.hearth.data.Uploads(dev.dickey.hearth.net.AttachmentsApi(web) { settings.serverNow() }, java.io.File(app.filesDir, "outgoing"))
    val chatsApi = dev.dickey.hearth.net.ChatsApi(web, activeProfile) { settings.serverNow() }
    val chatIndex: dev.dickey.hearth.data.ChatIndex = dev.dickey.hearth.data.ServerChatIndex(chatsApi, client.frames, client.connected, scope)
    private val recordingKeeper = dev.dickey.hearth.voice.RecordingKeeper(
        recordings, settings.serverAddress, client.frames, client.connected,
        there = { id -> try { chatsApi.get(id).deletedAt == null } catch (e: dev.dickey.hearth.net.ChatsException) { if (e.status == 404 && !e.oldServer) false else null } },
        scope,
    )
    /** The Inbox of the active profile. On a server without it its state says "not available" and no Inbox shows anywhere. */
    val inbox = dev.dickey.hearth.data.InboxRepository(
        chatsApi,
        hasInbox = { try { profilesApi.serverInfo().features.inbox } catch (e: dev.dickey.hearth.net.ProfileException) { if (e.status == 404) false else throw e } },
        profile = activeProfile,
        others = { profiles.state.value.profiles.filter { !it.archived }.map { it.id } },
        answerApproval = { id, allow -> brainApi.answerApproval(id, allow) },
        setAlways = { p, ask -> projectsApi.setAlways(p, ask.id, ask.tool, true) },
        isGone = { (it as? dev.dickey.hearth.net.BrainException)?.status == 404 },
        server = { serverAddress() }, cache = dev.dickey.hearth.data.InboxCache(File(app.filesDir, "inbox")),
        frames = client.frames, connected = client.connected, scope = scope,
    )
    private fun openProfiles(): List<String> = profiles.state.value.profiles.filter { !it.archived }.map { it.id }
    /** Questions the agent asked and waits for, of every profile. On a server that does not announce them nothing is asked. */
    val questions = dev.dickey.hearth.data.QuestionsRepository(
        chatsApi,
        hasQuestions = { try { profilesApi.serverInfo().features.questions } catch (e: dev.dickey.hearth.net.ProfileException) { if (e.status == 404) false else throw e } },
        // The app may have been started by its background connection alone: then nobody has read the profiles yet.
        profiles = { openProfiles().ifEmpty { profiles.refresh(); openProfiles() } },
        frames = client.frames, connected = client.connected, scope = scope,
    )
    /** Reminders that came and were not seen, of every profile. On a server that does not announce them nothing is asked. */
    val reminders = dev.dickey.hearth.data.RemindersRepository(
        chatsApi,
        hasReminders = { try { profilesApi.serverInfo().features.reminders } catch (e: dev.dickey.hearth.net.ProfileException) { if (e.status == 404) false else throw e } },
        profiles = { openProfiles().ifEmpty { profiles.refresh(); openProfiles() } },
        frames = client.frames, connected = client.connected, scope = scope,
    )
    /** The chat whose message box should be ready to type in when it opens ("Something else" on a question in the Inbox). */
    val writeIn = MutableStateFlow<String?>(null)
    /** An answer tapped in the Inbox. What went wrong is said at the bottom of the screen: the row may be gone by then. */
    fun answerFromInbox(a: dev.dickey.hearth.model.Asked, label: String) = scope.launch {
        when (val r = questions.answer(a, label)) {
            is dev.dickey.hearth.data.AnswerResult.Settled -> { questions.seen(a.q.chatId); snacks.tryEmit(dev.dickey.hearth.feature.shell.Snack(dev.dickey.hearth.feature.chat.QuestionText.settled(r.closed.message, r.closed.answer))) }
            is dev.dickey.hearth.data.AnswerResult.Failed -> snacks.tryEmit(dev.dickey.hearth.feature.shell.Snack(r.message))
            else -> {}
        }
        inbox.refresh()
    }
    /** The chat that was opened from the Inbox or from a notification: Back from it leads to the Inbox of its profile. */
    val inboxReturn = MutableStateFlow<String?>(null)
    /** The chat that was opened from a project's page: Back from it leads to that page. */
    val projectReturn = MutableStateFlow<dev.dickey.hearth.feature.projects.ProjectReturn?>(null)
    /** 1.29: projects of the active profile. On a server without them its state says "not available" and no projects UI shows. */
    val projectsApi = dev.dickey.hearth.net.ProjectsApi(web) { settings.serverNow() }
    val projects = dev.dickey.hearth.data.ProjectsRepository(
        projectsApi, { profilesApi.serverInfo().features }, activeProfile, dev.dickey.hearth.data.ProjectsCache(File(app.filesDir, "projects")), client.frames, client.connected, scope,
    )
    /** The layout the assistant gave Home. On a server without it its state says "not available" and Home is the standard one. */
    val layout = dev.dickey.hearth.data.LayoutRepository(
        projectsApi,
        hasLayout = { try { profilesApi.serverInfo().features.layout } catch (e: dev.dickey.hearth.net.ProfileException) { if (e.status == 404) false else throw e } },
        profile = activeProfile, server = { serverAddress() }, store = dev.dickey.hearth.data.LayoutStore(File(app.filesDir, "layout")),
        frames = client.frames, connected = client.connected, scope = scope,
    )
    /** The cards the assistant put on the projects' pages. */
    val pages = dev.dickey.hearth.data.PagesRepository(projectsApi, client.frames, scope)
    /** What keeps itself up to date on Home and on the projects' pages. */
    val lives = dev.dickey.hearth.data.LivesRepository(projectsApi, shown = { layout.refresh() }, page = { pages.load(it) }, chat = { chatCards.load(it) })
    /** The live cards inside the answers of a chat. */
    val chatCards: dev.dickey.hearth.data.ChatCardsRepository = dev.dickey.hearth.data.ChatCardsRepository(projectsApi, client.frames, client.state, scope) { said -> snacks.tryEmit(dev.dickey.hearth.feature.shell.Snack(said.words, said.back?.let { b -> { undoKept(b) } })) }
    /** Undo of a kept card, only while nothing newer stands there. */
    private fun undoKept(c: dev.dickey.hearth.feature.home.LayoutChange) {
        fun say(line: String) { snacks.tryEmit(dev.dickey.hearth.feature.shell.Snack(line)) }
        val now = if (c.project != null) pages.state.value[c.project]?.rev else layout.state.value.takeIf { it.profile == c.profile }?.rev
        if (now != null && now > c.rev || c.project == null && activeProfile() != c.profile) { say(dev.dickey.hearth.feature.live.ChatCardsLogic.CHANGED_SINCE); return }
        if (c.project != null) pages.back(c, done = { say(dev.dickey.hearth.feature.home.LayoutLogic.PAGE_AS_BEFORE) }, failed = ::say)
        else layout.back(c.previous, done = { say(dev.dickey.hearth.feature.home.LayoutLogic.AS_BEFORE) }, failed = ::say)
    }
    /** Text typed into a full-page editor and not saved yet. On disk, so it outlives rotation, the app being closed and a failed save. */
    val drafts = dev.dickey.hearth.feature.projects.DraftStore(File(app.filesDir, "drafts"))
    private val editors = java.util.concurrent.ConcurrentHashMap<String, dev.dickey.hearth.feature.projects.DocEditor>()
    /** The editor of a project's AGENTS.md. One per project for the life of the process, so a rotation keeps its state. */
    fun agentsEditor(id: String): dev.dickey.hearth.feature.projects.DocEditor = editors.getOrPut("agents-$id") {
        dev.dickey.hearth.feature.projects.DocEditor("agents-$id", drafts,
            read = { projectsApi.agents(id).let { dev.dickey.hearth.feature.projects.Doc(it.text, it.version, it.exists) } },
            write = { t, b -> projectsApi.saveAgents(id, t, b ?: "none").let { dev.dickey.hearth.feature.projects.Doc(t, it.version, true) } },
            current = { e -> dev.dickey.hearth.model.ProjectParse.agents(e.body?.obj("current"))?.let { dev.dickey.hearth.feature.projects.Doc(it.text, it.version, it.exists) } })
    }
    private val works = java.util.concurrent.ConcurrentHashMap<String, dev.dickey.hearth.feature.projects.ProjectWork>()
    /** A project's changed files, checks and Ship sheet. One per project for the life of the process. */
    fun projectWork(id: String): dev.dickey.hearth.feature.projects.ProjectWork = works.getOrPut(id) { dev.dickey.hearth.feature.projects.ProjectWork(id, projectsApi, projects, scope) }.also { it.start() }
    /** The editor of a profile's instructions. */
    fun instructionsEditor(profile: String): dev.dickey.hearth.feature.projects.DocEditor = editors.getOrPut("instructions-$profile") {
        dev.dickey.hearth.feature.projects.DocEditor("instructions-$profile", drafts,
            read = { projectsApi.instructions(profile).let { dev.dickey.hearth.feature.projects.Doc(it.first, it.second) } },
            write = { t, b -> projectsApi.saveInstructions(profile, t, b).let { dev.dickey.hearth.feature.projects.Doc(t, it.second) } },
            current = { e -> e.body?.obj("current")?.let { o -> o.str("text")?.let { dev.dickey.hearth.feature.projects.Doc(it, o.str("version")) } } })
    }
    /** The open "Add a repo" and "Make this a project" sheets, kept here so a rotation does not lose what was typed or found. */
    @Volatile var addRepo: dev.dickey.hearth.feature.projects.AddRepoController? = null
    @Volatile var makeProject: dev.dickey.hearth.feature.projects.MakeProjectController? = null
    /** The project the empty new chat belongs to: set by "New chat" on a project or by its chip. Forgotten by the next New chat, when a chat opens, and with the profile. */
    private val draftIn = kotlinx.coroutines.flow.MutableStateFlow<DraftIn?>(null)
    private data class DraftIn(val project: String, val blank: Int, val profile: String?) { fun holds(n: Int, cur: String?, active: String?) = blank == n && cur == null && profile == active }
    val draftProject: kotlinx.coroutines.flow.StateFlow<String?> = combine(draftIn, sessions.blanks, sessions.current, profiles.state) { d, n, cur, ps -> d?.takeIf { it.holds(n, cur, ps.active) }?.project }
        .stateIn(scope, kotlinx.coroutines.flow.SharingStarted.Eagerly, null)
    fun draftProjectNow(): String? = draftIn.value?.takeIf { it.holds(sessions.blanks.value, sessions.current.value, profiles.state.value.active) }?.project
    /** Only the project changes: what is in the box stays as it is. */
    fun setDraftProject(projectId: String?) { draftIn.value = projectId?.let { DraftIn(it, sessions.blanks.value, profiles.state.value.active) } }
    /**
     * Delete, after the question. Outlives the screen it was asked on: the answer may come when another chat is open, or while
     * this one is closing, and Undo must be offered all the same. [reopen] = Undo also opens the chat again, when this closed it
     * and the person has not gone on: no other chat opened, no other one deleted, and not this one again.
     */
    fun deleteChat(id: String, title: String, reopen: Boolean) { val mine = deletes.incrementAndGet(); scope.launch {
        if (!chatIndex.delete(id)) { snacks.tryEmit(dev.dickey.hearth.feature.shell.Snack(dev.dickey.hearth.feature.shell.notDeleted(title))); return@launch }
        val closed = sessions.leave(id); val blank = sessions.blanks.value
        snacks.tryEmit(dev.dickey.hearth.feature.shell.Snack("Deleted $title", undo = { scope.launch { chatIndex.restore(id); if (closed && reopen && deletes.get() == mine) sessions.reopen(id, blank) } }))
    } }
    private val deletes = java.util.concurrent.atomic.AtomicInteger()

    suspend fun newProjectChat(projectId: String) { sessions.blank(); setDraftProject(projectId); cameFrom.value = projectId }
    /** The project the person was in when they asked for the new chat: its chip offers that one first. */
    val cameFrom = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    /** New chat: a plain one, wherever it is asked for. */
    suspend fun newPlainChat() {
        projectReturn.value = null
        cameFrom.value = sessions.current.value?.let { id -> chatIndex.chats.value.firstOrNull { it.id == id }?.projectId } ?: draftProjectNow()
        sessions.blank()
    }

    /** The first message of a new chat, waiting for its session to open. */
    val pendingFirst = java.util.concurrent.ConcurrentHashMap<String, dev.dickey.hearth.feature.chat.PendingFirst>()
    /** A line at the bottom of the screen, with an optional Undo. */
    val snacks = kotlinx.coroutines.flow.MutableSharedFlow<dev.dickey.hearth.feature.shell.Snack>(extraBufferCapacity = 8)

    val memory = ServerMemoryRepository(ServerBrainRepository(brainApi, BrainCodecs.memory))
    val skills = ServerSkillsRepository(ServerBrainRepository(brainApi, BrainCodecs.skills))
    val automations = ServerAutomationsRepository(ServerBrainRepository(brainApi, BrainCodecs.automations))
    val knowledge = ServerKnowledgeRepository(ServerBrainRepository(brainApi, BrainCodecs.knowledge))
    val changes = ChangesRepository(brainApi)
    val access = AccessRepository(brainApi)
    val ha = dev.dickey.hearth.data.HaRepository(brainApi)

    private val scopeLock = kotlinx.coroutines.sync.Mutex()
    private var scopedFor: String? = null

    /** Everything that belongs to the profile on screen is dropped and asked for again (the chat list, Brain, Files, the disk copies). */
    suspend fun reloadProfileScope() = scopeLock.withLock {
        val p = profiles.state.value.active ?: return@withLock
        if (p == scopedFor) return@withLock
        val first = scopedFor == null
        scopedFor = p
        // First, before anything is asked: no row of the profile just left may stay on screen.
        inbox.turn(); layout.turn()
        library.switchProfile(p)
        if (!first) { memory.reset(); skills.reset(); automations.reset(); knowledge.reset(); changes.reset() }
        if (first) chatIndex.refresh() else chatIndex.reload()
        projects.reload()
        inbox.reload()
        layout.refresh()
    }

    /** "Try again" of the menu: connect if the connection is gone (the lists are read then), else read them again. */
    fun retryLists() { if (!client.isConnected) client.reconnectNow() else scope.launch { chatIndex.refresh(); projects.refresh() } }

    /**
     * Switch profile like switching account: the lists follow, the old profile's last chat is remembered, and this one's last chat
     * (or the empty new chat) opens. False when the server refused.
     */
    suspend fun switchProfile(id: String): Boolean {
        val old = profiles.state.value.active
        if (id == old) return true
        old?.let { settings.setLastChat(it, sessions.current.value) }
        if (!profiles.switchTo(id)) return false
        projectReturn.value = null
        reloadProfileScope()
        val last = settings.lastChat(id)
        if (last != null && chatIndex.chats.value.any { it.id == last }) sessions.openChat(last) else sessions.blank()
        return true
    }

    /** A notification, widget or search result for a chat that may belong to another profile: switch first, then open it. */
    suspend fun openAcrossProfiles(sid: String) {
        if (profiles.state.value.available == null) profiles.refresh()
        val chat = chatIndex.chats.value.firstOrNull { it.id == sid } ?: runCatching { chatsApi.get(sid) }.getOrNull()
        val pid = chat?.profileId
        val active = profiles.state.value.active
        dev.dickey.hearth.data.ProfileRouting.switchTarget(pid, active)?.let { switchProfile(it) }
        sessions.openChat(sid)
    }

    /** Reload everything the Brain screens show. */
    suspend fun refreshBrain() { memory.refresh(); skills.refresh(); automations.refresh(); knowledge.refresh() }

    /** A chat by its id or its session's, whichever profile it is in (of another one only its profile and Inbox mark are known). */
    private fun chatNamed(sid: String, mine: List<dev.dickey.hearth.data.ChatSummary> = chatIndex.chats.value, others: Map<String, dev.dickey.hearth.data.ChatSummary> = chatIndex.elsewhere.value) =
        mine.firstOrNull { it.id == sid || it.sessionId == sid } ?: others[sid] ?: others.values.firstOrNull { it.sessionId == sid }

    val notifier by lazy {
        Notifier(app).also { n ->
            // A reply needs the chat and its profile; one this phone cannot place gets none, nor does a server that has no such call.
            n.replyIn = { sid -> chatNamed(sid)?.let { c -> c.profileId?.let { c.id to it } }.takeIf { projects.state.value.features.chatMessages } }
            // With more than one profile a notification names the one it belongs to. A chat this phone cannot place is not named.
            // It came with the Inbox: on a server without it notifications are as they were.
            n.profileOf = { sid -> profiles.state.value.takeIf { st -> inbox.state.value.available && st.profiles.count { !it.archived } > 1 }?.let { st -> sid?.let(::chatNamed)?.let { c -> if (c.profileId == null) st.current else st.profiles.firstOrNull { it.id == c.profileId } }?.name } }
        }
    }
    /** Home-screen widgets: fed by RunWatcher and by the current profile; the two shortcut commands from them land in [chatCommand]. */
    val widgetBridge by lazy { dev.dickey.hearth.widget.WidgetBridge(app, scope) }
    val chatCommand = MutableStateFlow<String?>(null)
    /** The chat the server just made for live: its screen starts to listen when it opens. */
    val liveChat = MutableStateFlow<String?>(null)
    /** The project a chat belongs to, as far as this phone knows (the profile on screen). */
    private fun projectOf(sid: String) = chatIndex.chats.value.firstOrNull { it.id == sid || it.sessionId == sid }?.projectId?.let { pid -> projects.state.value.takeIf { it.available }?.byId(pid) }
    fun projectName(chat: String): String? = projectOf(chat)?.name
    /** The person is looking at [chat] now. `open` is the session a chat runs in now. */
    private fun chatOnScreen(chat: String) = visible.value && sessions.open.value?.let { it == chat || it == sessionOf(chat) } == true
    /** The person asked for this very time: quiet hours do not take a reminder's sound. A profile whose notifications are off does. */
    fun remindsSilently(profile: String?): Boolean = profiles.state.value.profiles.firstOrNull { it.id == profile }?.notifications?.enabled == false
    val reminderWatcher by lazy { dev.dickey.hearth.notify.ReminderWatcher(reminders.state, notifier, dev.dickey.hearth.notify.NotedQuestions(File(app.filesDir, "inbox/reminders-noted")),
        wanted = { settings.notifyAutomation.first() }, onScreen = ::chatOnScreen,
        silent = ::remindsSilently, scope = scope) }
    val questionWatcher by lazy { dev.dickey.hearth.notify.QuestionWatcher(questions.state, notifier, dev.dickey.hearth.notify.NotedQuestions(File(app.filesDir, "inbox/questions-noted")),
        wanted = { settings.notifyApproval.first() },
        onScreen = ::chatOnScreen,
        project = ::projectName, title = { chat -> chatIndex.chats.value.firstOrNull { it.id == chat }?.title },
        silent = { p -> profiles.state.value.profiles.firstOrNull { it.id == p }?.notifications?.silentAt(java.time.LocalTime.now()) == true }, scope = scope) }
    val runWatcher by lazy { RunWatcher(app, client, sessions, settings, transcripts, notifier, visible, scope, files, widgets = widgetBridge,
        project = ::projectOf, quiet = { sid ->
        val st = profiles.state.value
        (st.profiles.firstOrNull { it.activeTopic == sid } ?: st.current)?.notifications
    },
        inbox = { sid -> chatNamed(sid)?.inbox },
        failed = { sid ->
            // The run ended in an error. The server says separately whether that was a failure (a person's Stop is not): wait a moment for it.
            if (!inbox.state.value.available) false
            else kotlinx.coroutines.withTimeoutOrNull(1500) { combine(chatIndex.chats, chatIndex.elsewhere) { l, o -> chatNamed(sid, l, o)?.inbox }.first { it?.failed == true } } != null
        }) }
    /** 1.29: Ship, checks and downloads that end while the person is elsewhere. */
    val projectWatcher by lazy { dev.dickey.hearth.notify.ProjectWatcher(projects.state, notifier,
        watching = { if (!visible.value) null else sessions.current.value?.let { cur -> chatIndex.chats.value.firstOrNull { it.id == cur }?.projectId } },
        allowed = { chat -> settings.notifyDone.first() && profiles.state.value.let { st -> (st.profiles.firstOrNull { p -> chat != null && chatIndex.chats.value.firstOrNull { it.id == chat }?.profileId == p.id } ?: st.current)?.notifications?.silentAt(java.time.LocalTime.now()) != true } },
        scope = scope) }
    /** The person wants Hearth to keep listening in the background, and there is a server to listen to. */
    val listening: kotlinx.coroutines.flow.StateFlow<Boolean> = combine(settings.listen, settings.server) { l, s -> l && s != null }
        .stateIn(scope, SharingStarted.Eagerly, false)
    /** The phone's microphone; tests put a fake one here before a chat opens. */
    @Volatile var recorder: dev.dickey.hearth.voice.MicInput = Recorder()
    val stt = RemoteStt(http) { settings.stt.first() }
    val speech = RemoteSpeech(http, app.cacheDir, config = { settings.tts.first() })

    /** Set by the open live chat so the notification's End button can hang up. */
    @Volatile var liveEnd: (() -> Unit)? = null

    /** 1.29: which providers each profile may use. */
    val providerAccess = dev.dickey.hearth.data.AccessStore(projectsApi)
    /** The connectors of the Claude account, per profile. */
    val connectors = dev.dickey.hearth.data.ConnectorsStore(projectsApi, dev.dickey.hearth.data.ConnectorsCache(File(app.filesDir, "connectors"))) { settings.serverNow()?.address }
    /** 1.29: the earlier parts and handoffs of chats that changed engine. */
    val chatParts = dev.dickey.hearth.data.ChatParts(
        sessions = { projectsApi.sessions(it) },
        read = { sid ->
            val data = client.request("sessions.attach", sid)
            if (!sessions.isRunning(sid)) runCatching { client.detachUnless(sid) { sessions.isHeld(sid) } }
            data["entries"].let { it as? kotlinx.serialization.json.JsonArray }?.mapNotNull { it as? kotlinx.serialization.json.JsonObject }.orEmpty()
        },
        cache = transcripts,
    )
    /** How many times each chat's screen let go of a session (an engine switch): a screen never gets a let-go view model back. */
    val chatTurns = java.util.concurrent.ConcurrentHashMap<String, Int>()
    /** What each chat's message box held (typed text, messages waiting for a connection), on disk: it outlives the app being closed. */
    val composerDisk = dev.dickey.hearth.feature.chat.ComposerDisk(drafts)
    /** The server a message written now is for: the one the socket is for, else the saved one. */
    fun serverAddress(): String? = client.address ?: kotlinx.coroutines.runBlocking { settings.serverNow()?.address }
    /** Every message from Send until the server has answered for it, on disk (see [dev.dickey.hearth.feature.chat.KeptSend]). */
    val sendLedger = dev.dickey.hearth.feature.chat.SendLedger(File(app.filesDir, "outbox"))
    /** Replies typed in a notification. */
    val replies = dev.dickey.hearth.data.ReplySender(chatsApi, sendLedger, ::serverAddress, ::sessionOf)
    /** Sends the kept messages of chats nobody has open, when the connection comes back. */
    /** The session a chat runs in now (a chat that changed engine runs in another one). */
    fun sessionOf(chat: String): String = dev.dickey.hearth.feature.chat.ChatSeats.seat(chat, chatIndex.chats.value.firstOrNull { it.id == chat }, null, transcripts.loadMeta(chat)).session
    private var queuesMoved = false
    /**
     * 1.29.1 kept each chat's offline queue beside its typed text: they all move to the kept messages, once per run of the app.
     * Started off the main thread at start-up; a chat screen calls it too before it reads its messages, and waits here if the
     * move is still at work, so that a message is never read from neither place. Returns how many moved.
     */
    @Synchronized fun moveQueues(): Int {
        if (queuesMoved) return 0
        val here = serverAddress() ?: return 0
        queuesMoved = true
        return runCatching { composerDisk.moveQueues(sendLedger, here, ::sessionOf) { profileOf(it)?.id } }.getOrDefault(0)
    }
    val sendHub: dev.dickey.hearth.feature.chat.SendHub by lazy {
        dev.dickey.hearth.feature.chat.SendHub(sendLedger, client, sessions, scope, ::serverAddress, sessionOf = ::sessionOf,
            // The screen's rule (ChatViewModel.blocked) for a chat nobody has open: its own model was switched off for the profile.
            blocked = { chat, c ->
                val ref = c.state.value.model
                val pid = profileOf(chat)?.id ?: profiles.state.value.active
                ref != null && projects.state.value.features.perChatModel &&
                    dev.dickey.hearth.feature.profiles.AccessLogic.chatBlocked(profiles.allowedFor(profiles.state.value, pid, chat)?.firstOrNull { it.ref == ref }, "", "") != null
            },
            // Only the server can say that a chat is gone for good: "no such chat", not a failed call.
            gone = { chat -> try { chatsApi.get(chat); false } catch (e: dev.dickey.hearth.net.ChatsException) { e.status == 404 && e.code == "not_found" } },
            controller = { s, c -> chat(s, c) })
    }
    /** What was typed in a chat when it changed engine: the screen attaches to another session and the text must come along. */
    val composerCarry = java.util.concurrent.ConcurrentHashMap<String, dev.dickey.hearth.feature.chat.Carried>()

    /** Let the tool [ask] is about run without a question in the profile of [chatId], or ask again. Throws when the server did not take it. */
    suspend fun setAlways(chatId: String, ask: dev.dickey.hearth.model.ConnectorAsk, allow: Boolean) {
        projectsApi.setAlways(profileOf(chatId)?.id ?: throw dev.dickey.hearth.net.ProjectsException("Couldn\u2019t tell which profile this chat is in. Nothing was answered.", 400), ask.id, ask.tool, allow)
    }

    /** The controller of [chatId], attached to [id]: the chat's own id until it changes engine, then the session it runs in now. */
    fun chat(id: String, chatId: String = id) = ChatController(
        id, client, sessions, transcripts, scope,
        earlier = { before ->
            val me = chatIndex.chats.value.firstOrNull { it.id == chatId }
            if (id != chatId || (me?.engineSwitches ?: 0) > 0) (if (before == id) chatParts.earlier(chatId, id) else null)
            else {
                if (profiles.state.value.available == null) profiles.refresh()
                if (profiles.state.value.available == true) profiles.timeline(before) else null
            }
        },
        autocompact = { profiles.state.value.current?.autocompact ?: dev.dickey.hearth.model.Profile.DEFAULT_AUTOCOMPACT },
        always = { ask -> setAlways(chatId, ask, true) },
        restAgain = { id -> replies.again(id) },
        restAnswer = { approval, allow -> brainApi.answerApproval(approval, allow) },
        engine = { chatIndex.chats.value.firstOrNull { it.id == chatId }?.engine ?: profileOf(chatId)?.engine },
        ownModels = { projects.state.value.features.claudeOwnModels },
        sends = dev.dickey.hearth.feature.chat.ChatSends(sendLedger, chatId, id, ::serverAddress) { chatIndex.chats.value.firstOrNull { it.id == chatId }?.profileId ?: profileOf(chatId)?.id },
    ).also { it.clock = android.os.SystemClock::elapsedRealtime }

    /** The profile a chat is in, or null when the chat list doesn't know the chat: see [dev.dickey.hearth.data.ChatProfiles.of]. */
    fun profileOf(chatId: String): dev.dickey.hearth.model.Profile? = profiles.state.value.let { st -> dev.dickey.hearth.data.ChatProfiles.of(chatId, chatIndex.chats.value, st.profiles, st.current) }

    fun start() {
        // The socket is up while the app is visible or a run is live; otherwise it is closed to save battery.
        combine(settings.server, combine(visible, liveOpen, listening) { a, b, l -> a || b || l }, sessions.sessions) { server, vis, list ->
            if (server == null) null else if (vis || list.any { it.status == "streaming" || it.status == "needs_input" }) server else null
        }.onEach { if (it == null) client.disconnect() else client.connect(it) }.launchIn(scope)
        visible.onEach { if (it) updates.onAppForeground() else updates.onAppBackground() }.launchIn(scope)
        listening.onEach { if (it) dev.dickey.hearth.notify.ListenService.start(app) else dev.dickey.hearth.notify.ListenService.stop(app) }.launchIn(scope)
        runWatcher.start()
        projectWatcher.start()
        questionWatcher.start()
        recordingKeeper.start()
        reminderWatcher.start()
        // Messages waiting in chats nobody has open go out when the connection is back.
        sendHub.start()
        // 1.29.1 kept offline queues beside the typed text: all of them move to the kept messages now, then go like the rest.
        scope.launch(Dispatchers.IO) { if (moveQueues() > 0 && client.isConnected) runCatching { sendHub.flush() } }
        // The widget names a project that is shipping or ready to ship when no chat is working.
        projects.state.map { dev.dickey.hearth.widget.WidgetWorkLogic.of(it.projects) }.distinctUntilChanged().onEach { widgetBridge.work(it) }.launchIn(scope)
        scope.launch { projects.restore() }
        scope.launch(Dispatchers.IO) { inbox.restore() }
        scope.launch(Dispatchers.IO) { layout.restore() }
        profiles.state.map { it.active }.distinctUntilChanged().onEach { if (it != null) runCatching { reloadProfileScope() } }.launchIn(scope)
        // 1.13: automations post into their own chats; a post target left by an older app must go, once.
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { client.connected.collect { if (!settings.targetCleared()) runCatching { brainApi.setTarget(null); settings.setTargetCleared() } } }
        // The widgets show the current profile's name and accent (stored on the phone).
        combine(profiles.state, profiles.accents, settings.appearance, layout.state) { st, acc, look, home -> st.current?.takeIf { st.available == true }?.name to home.of(st.active).accent(profiles.accentFor(st, acc, look.accent)).value }
            .onEach { (name, accent) -> widgetBridge.profile(name, accent) }.launchIn(scope)
        // The server tells every connection when an artifact or file is added, renamed, changed or deleted: refresh the open lists.
        library.listen(client.frames, client.connected)
    }
}

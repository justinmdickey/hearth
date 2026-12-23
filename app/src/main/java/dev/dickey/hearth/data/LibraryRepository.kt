package dev.dickey.hearth.data

import dev.dickey.hearth.model.ArtifactItem
import dev.dickey.hearth.model.FileItem
import dev.dickey.hearth.model.LibSort
import dev.dickey.hearth.model.Origin
import dev.dickey.hearth.net.LibraryApi
import dev.dickey.hearth.net.LibraryException
import dev.dickey.hearth.net.arr
import dev.dickey.hearth.net.asObj
import dev.dickey.hearth.net.bool
import dev.dickey.hearth.net.long
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/** What a list screen shows. [offline] = the last list that loaded is on screen; actions go grey. */
data class LibState<T>(
    val items: List<T> = emptyList(),
    val loaded: Boolean = false,
    val loading: Boolean = false,
    val offline: Boolean = false,
    val query: String = "",
    val sort: LibSort = LibSort.Newest,
    /** The Delete snackbar: [pendingTitle] is on screen until the five seconds pass. */
    val pendingTitle: String? = null,
)

object LibraryLogic {
    /** Pinned first, then [sort]. The server does this online; the app does it for the cached list. */
    fun <T> arrange(items: List<T>, sort: LibSort, pinned: (T) -> Boolean, name: (T) -> String, time: (T) -> String, size: (T) -> Long = { 0 }): List<T> {
        val cmp = when (sort) {
            LibSort.Newest -> compareByDescending<T> { time(it) }
            LibSort.Name -> compareBy<T> { name(it).lowercase() }
            LibSort.Size -> compareByDescending<T> { size(it) }
        }
        return items.sortedWith(compareByDescending<T> { pinned(it) }.then(cmp))
    }

    fun matches(q: String, vararg fields: String?): Boolean = q.isBlank() || fields.any { it?.contains(q.trim(), ignoreCase = true) == true }

    /** "Today", "Yesterday", "Dec 13" from an ISO time. */
    fun day(iso: String, now: java.time.LocalDate = java.time.LocalDate.now(), zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): String {
        val d = try { java.time.Instant.parse(iso).atZone(zone).toLocalDate() } catch (_: Exception) { return "" }
        return when {
            d == now -> "Today"; d == now.minusDays(1) -> "Yesterday"
            else -> d.month.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.ENGLISH) + " " + d.dayOfMonth + if (d.year != now.year) ", ${d.year}" else ""
        }
    }

    fun size(bytes: Long): String = when {
        bytes < 1000 -> "$bytes B"
        bytes < 1_000_000 -> "${(bytes + 500) / 1000} KB"
        bytes < 1_000_000_000 -> if (bytes < 10_000_000) "%.1f MB".format(java.util.Locale.ENGLISH, bytes / 1e6) else "${(bytes + 500_000) / 1_000_000} MB"
        else -> "%.1f GB".format(java.util.Locale.ENGLISH, bytes / 1e9)
    }

    /** The file's short type tile text: "PDF", "CSV", or "FILE" when it has none. */
    fun tile(type: String): String = type.uppercase().take(4).ifBlank { "FILE" }
}

/**
 * One list (artifacts or files): fetches every page, keeps the last good list on disk, answers `library.changed` by refreshing,
 * and deletes after a five-second Undo. Offline, it keeps showing the cached list.
 */
class LibraryList<T>(
    private val scope: CoroutineScope,
    private var cache: File?,
    private val sortOf: (LibSort) -> Unit,
    private val key: (T) -> String,
    private val fetch: suspend (q: String, sort: LibSort) -> List<T>,
    private val encode: (T) -> JsonObject,
    private val decode: (JsonObject) -> T?,
    private val arrangeLocal: (List<T>, LibSort) -> List<T>,
    private val matchLocal: (T, String) -> Boolean,
    private val patch: suspend (T, pin: Boolean?, name: String?) -> T,
    private val remove: suspend (T) -> Unit,
    private val titleOf: (T) -> String,
    private val undoMs: Long = 5000,
) {
    private val _state = MutableStateFlow(LibState<T>())
    val state: StateFlow<LibState<T>> = _state.asStateFlow()
    /** The last unfiltered list the server gave, or the one saved on disk. */
    private var all: List<T> = emptyList()
    private val lock = Mutex()
    private var pending: Pair<T, Job>? = null
    private var loadedCache = false
    private val _problem = MutableStateFlow<String?>(null)
    val problem: StateFlow<String?> = _problem.asStateFlow()
    fun clearProblem() { _problem.value = null }

    /** The profile changed: forget the list, the pending delete and the old disk copy; the next refresh reads this profile's own. */
    fun reset(newCache: File?) {
        pending?.second?.cancel(); pending = null
        cache = newCache; loadedCache = false; all = emptyList()
        _state.update { LibState<T>(sort = it.sort) }
    }

    private fun loadCache() {
        if (loadedCache) return
        loadedCache = true
        val text = cache?.takeIf { it.exists() }?.let { runCatching { it.readText() }.getOrNull() } ?: return
        val items = parseObject(text)?.arr("items")?.mapNotNull { it.asObj()?.let(decode) } ?: return
        if (items.isNotEmpty()) { all = items; show(offline = false) }
    }

    private fun visible(items: List<T>) = items.filter { pending?.first?.let { p -> key(p) == key(it) } != true }

    private fun show(offline: Boolean, loaded: Boolean = true) = _state.update { s ->
        val base = if (s.query.isBlank() && !offline) all else arrangeLocal(all.filter { matchLocal(it, s.query) }, s.sort)
        s.copy(items = visible(base), loaded = loaded || s.loaded, loading = false, offline = offline)
    }

    /** Reload the list for the current query and sort. */
    suspend fun refresh() {
        loadCache()
        _state.update { it.copy(loading = true) }
        lock.withLock {
            val s = _state.value
            try {
                val items = fetch(s.query, s.sort)
                if (s.query.isBlank()) { all = items; save() }
                else _state.update { it.copy(items = visible(items), loaded = true, loading = false, offline = false) }
                if (s.query.isBlank()) show(offline = false)
            } catch (e: CancellationException) { throw e } catch (e: LibraryException) {
                if (e.offline) show(offline = true) else { _state.update { it.copy(loading = false, loaded = true) }; _problem.value = e.message }
            } catch (_: Exception) { show(offline = true) }
        }
    }

    suspend fun search(q: String) { _state.update { it.copy(query = q) }; if (_state.value.offline) show(offline = true) else refresh() }
    suspend fun sort(v: LibSort) { sortOf(v); _state.update { it.copy(sort = v) }; if (_state.value.offline) show(offline = true) else refresh() }
    fun setSort(v: LibSort) { _state.update { it.copy(sort = v) } }

    private fun save() {
        val f = cache ?: return
        runCatching { f.parentFile?.mkdirs(); f.writeText(buildJsonObject { put("items", JsonArray(all.take(500).map(encode))) }.toString()) }
    }

    /** Pin or unpin. The row changes at once and is put back if the server says no. */
    suspend fun pin(item: T, pinned: Boolean) = change(item) { patch(item, pinned, null) }
    suspend fun rename(item: T, name: String) = change(item) { patch(item, null, name) }

    private suspend fun change(item: T, call: suspend () -> T) {
        try { call(); _problem.value = null } catch (e: CancellationException) { throw e } catch (e: LibraryException) { _problem.value = e.message }
        refresh()
    }

    /** Hide the row now; call the server when the five seconds pass. */
    fun delete(item: T) {
        flushPending()
        val job = scope.launch {
            delay(undoMs)
            commit()
        }
        pending = item to job
        _state.update { it.copy(pendingTitle = titleOf(item)) }
        show(offline = _state.value.offline)
    }

    private suspend fun commit() {
        val p = pending ?: return
        pending = null
        _state.update { it.copy(pendingTitle = null) }
        try { remove(p.first); _problem.value = null } catch (e: CancellationException) { throw e } catch (e: LibraryException) { if (!e.gone) _problem.value = e.message }
        refresh()
    }

    fun undo() {
        val p = pending ?: return
        p.second.cancel(); pending = null
        _state.update { it.copy(pendingTitle = null) }
        show(offline = _state.value.offline)
    }

    /** A new delete (or leaving the app) settles the earlier one now. */
    private fun flushPending() {
        val p = pending ?: return
        p.second.cancel()
        scope.launch { commit() }
    }

    val hasPending get() = pending != null
}

/** Both lists and the live-update hook. */
class LibraryRepository(private val api: LibraryApi, private val scope: CoroutineScope, private val dir: File?, private val settings: SettingsStore? = null, undoMs: Long = 5000) {
    val artifacts = LibraryList<ArtifactItem>(
        scope, dir?.let { File(it, "artifacts.json") }, { s -> settings?.let { scope.launch { it.setArtifactSort(s) } } }, { it.id },
        { q, s -> all { c -> api.artifacts(q, s, c) } }, ::encodeArtifact, ::decodeArtifact,
        { l, s -> LibraryLogic.arrange(l, s, { it.pinned }, { it.title }, { it.created }) },
        { a, q -> LibraryLogic.matches(q, a.title, a.automation?.name) },
        { a, pin, name -> api.patchArtifact(a.id, name, pin) }, { api.deleteArtifact(it.id) }, { it.title }, undoMs,
    )
    val files = LibraryList<FileItem>(
        scope, dir?.let { File(it, "files.json") }, { s -> settings?.let { scope.launch { it.setFileSort(s) } } }, { it.path },
        { q, s -> all { c -> api.files(q, s, c) } }, ::encodeFile, ::decodeFile,
        { l, s -> LibraryLogic.arrange(l, s, { it.pinned }, { it.name }, { it.modified }, { it.size }) },
        { f, q -> LibraryLogic.matches(q, f.path, f.automation?.name) },
        { f, pin, name -> api.patchFile(f.path, name, pin) }, { api.deleteFile(it.path) }, { it.name }, undoMs,
    )

    private suspend fun <T> all(page: suspend (String?) -> dev.dickey.hearth.model.LibraryPage<T>): List<T> {
        val out = ArrayList<T>(); var cursor: String? = null
        repeat(30) { val p = page(cursor); out += p.items; cursor = p.next; if (cursor == null) return out }
        return out
    }

    private val _version = MutableStateFlow(0)
    /** Counts every `library.changed` and reconnect: the chat re-asks which of its artifacts are gone. */
    val version: StateFlow<Int> = _version.asStateFlow()
    private val _gone = MutableStateFlow<Set<String>>(emptySet())
    /** Ids of deleted artifacts in the open conversation (the chat card reads "Deleted"). */
    val gone: StateFlow<Set<String>> = _gone.asStateFlow()

    /** 1.14: each profile has its own lists and its own disk copy (Personal keeps the original place). */
    fun switchProfile(profile: String?) {
        val d = if (dir == null || profile == null || profile == "personal") dir else File(dir, "p-$profile")
        artifacts.reset(d?.let { File(it, "artifacts.json") }); files.reset(d?.let { File(it, "files.json") })
        _gone.value = emptySet()
    }

    /** A `library.changed` event, or a reconnect: refresh whatever has been opened. */
    suspend fun changed() {
        _version.update { it + 1 }
        if (artifacts.state.value.loaded) artifacts.refresh()
        if (files.state.value.loaded) files.refresh()
    }

    /** Which artifacts of [session] were deleted. Keeps the last answer when the server cannot be reached. */
    suspend fun refreshGone(session: String) {
        try { _gone.value = all { c -> api.artifacts(session = session, deleted = true, cursor = c) }.filter { it.deleted }.map { it.id }.toSet() }
        catch (e: CancellationException) { throw e } catch (_: Exception) { }
    }

    /** Hook up the socket: a `library.changed` push (any kind, any change, even one this app does not know) or a reconnect refreshes the open lists. */
    fun listen(frames: kotlinx.coroutines.flow.Flow<dev.dickey.hearth.net.Frame>, connected: kotlinx.coroutines.flow.Flow<Int>) {
        frames.onEach { if (it.type == "library.changed") changed() }.launchIn(scope)
        // Listening before this returns: a connection that completes right now is not missed.
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { connected.collect { changed() } }
    }

    /** Start with the saved sorts. */
    suspend fun restoreSort() { settings?.let { artifacts.setSort(it.artifactSort.first()); files.setSort(it.fileSort.first()) } }

    companion object {
        fun encodeOrigin(o: Origin?): kotlinx.serialization.json.JsonElement = if (o == null) kotlinx.serialization.json.JsonNull else buildJsonObject { put("id", o.id); put("name", o.name) }
        fun encodeArtifact(a: ArtifactItem) = buildJsonObject { put("id", a.id); put("title", a.title); put("created", a.created); put("pinned", a.pinned); put("session", a.session); put("message", a.message); put("automation", encodeOrigin(a.automation)) }
        fun decodeArtifact(o: JsonObject): ArtifactItem? = o.str("id")?.let { ArtifactItem(it, o.str("title").orEmpty(), o.str("created").orEmpty(), o.bool("pinned") == true, o.str("session"), o.str("message"), o.obj("automation")?.let { x -> x.str("name")?.let { n -> Origin(x.str("id"), n) } }) }
        fun encodeFile(f: FileItem) = buildJsonObject { put("path", f.path); put("name", f.name); put("type", f.type); put("mime", f.mime); put("size", f.size); put("modified", f.modified); put("pinned", f.pinned); put("session", f.session); put("message", f.message); put("automation", encodeOrigin(f.automation)) }
        fun decodeFile(o: JsonObject): FileItem? = o.str("path")?.let { FileItem(it, o.str("name") ?: it.substringAfterLast('/'), o.str("type").orEmpty(), o.str("mime").orEmpty(), o.long("size") ?: 0, o.str("modified").orEmpty(), o.bool("pinned") == true, o.str("session"), o.str("message"), o.obj("automation")?.let { x -> x.str("name")?.let { n -> Origin(x.str("id"), n) } }) }
    }
}

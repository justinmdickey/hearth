package dev.dickey.hearth.feature.projects

import dev.dickey.hearth.net.HJson
import dev.dickey.hearth.net.ProjectsException
import dev.dickey.hearth.net.str
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/** A text on the server with the version it was read at ("none" = there is no file yet). */
data class Doc(val text: String, val version: String?, val exists: Boolean = true)

/** Text typed but not saved yet, on disk, so it outlives a rotation, the app being closed, and a failed save. */
class DraftStore(private val dir: File) {
    private fun file(key: String) = File(dir, key.filter { it.isLetterOrDigit() || it == '-' || it == '_' } + ".draft")
    fun load(key: String): Doc? = try {
        file(key).takeIf { it.exists() }?.let { f -> (HJson.parseToJsonElement(f.readText()) as? JsonObject)?.let { o -> o.str("text")?.let { Doc(it, o.str("base")) } } }
    } catch (_: Exception) { null }
    @Synchronized fun save(key: String, text: String, base: String?) {
        try { dir.mkdirs(); val tmp = File(dir, file(key).name + ".tmp"); tmp.writeText(buildJsonObject { put("text", text); base?.let { put("base", it) } }.toString()); tmp.renameTo(file(key)) } catch (_: Exception) {}
    }
    fun clear(key: String) { runCatching { file(key).delete() } }
    /** The keys on disk that start with [prefix], each with when its file was last written. */
    fun keys(prefix: String): List<Pair<String, Long>> = runCatching { dir.listFiles().orEmpty().filter { it.name.startsWith(prefix) && it.name.endsWith(".draft") }.map { it.name.removeSuffix(".draft") to it.lastModified() } }.getOrDefault(emptyList())
}

/**
 * [text] is what is in the field. [base] is what the server had when it was read. [theirs] is set when the server's text
 * changed underneath: the typed text stays in the field until the person chooses.
 */
data class DocState(
    val loading: Boolean = true, val text: String = "", val base: Doc? = null, val saving: Boolean = false,
    /** Loading or saving failed: one line saying what to do. The typed text is untouched. */
    val problem: String? = null, val loadFailed: Boolean = false,
    val theirs: Doc? = null,
    /** The text came back from the phone's copy of an unfinished edit. */
    val restored: Boolean = false,
    /** The version that was replaced when the person chose between two: set aside on the phone, never deleted by a choice. */
    val setAside: String? = null,
    /** Which one was kept just now: "mine" or "saved"; null when no choice was just made. */
    val kept: String? = null,
    /** The save that was refused found a newer text (as opposed to it being noticed on opening). */
    val refused: Boolean = false,
    val savedOnce: Boolean = false,
) {
    val dirty get() = base == null && text.isNotEmpty() || base != null && text != base.text
    val canSave get() = !loading && !saving && theirs == null && dirty && !loadFailed
    val isNew get() = base != null && !base.exists
}

/**
 * An editor for one text that others can change too (AGENTS.md, a profile's instructions). The rule: typed text is never
 * lost. A failed save keeps it; a save refused because the server's text changed keeps it and offers both; an unfinished
 * edit comes back after the app was closed.
 */
class DocEditor(
    private val key: String,
    private val drafts: DraftStore?,
    private val read: suspend () -> Doc,
    /** Saves [text] over the version [base]; throws [ProjectsException], whose `current` is the server's text on a conflict. */
    private val write: suspend (text: String, base: String?) -> Doc,
    private val current: (ProjectsException) -> Doc?,
) {
    private val _state = MutableStateFlow(DocState())
    val state: StateFlow<DocState> = _state.asStateFlow()

    suspend fun open() {
        val draft = drafts?.load(key)
        _state.update { it.copy(loading = true, problem = null, loadFailed = false, text = if (it.text.isEmpty() && draft != null) draft.text else it.text, restored = it.restored || (it.text.isEmpty() && draft != null)) }
        try {
            val doc = read()
            _state.update { s ->
                val mine = s.text
                when {
                    // Nothing typed: show the server's text.
                    draft == null && (s.base == null || mine == s.base.text) -> s.copy(loading = false, text = doc.text, base = doc, restored = false)
                    // A draft (or typing) based on the version the server still has: carry on.
                    (draft?.version ?: s.base?.version) == doc.version -> s.copy(loading = false, base = doc, restored = draft != null && mine != doc.text)
                    mine == doc.text -> s.copy(loading = false, base = doc, restored = false)
                    // The server moved on while the text was being typed: keep it and ask.
                    else -> s.copy(loading = false, base = s.base ?: doc, theirs = doc)
                }
            }
            if (!_state.value.dirty && _state.value.theirs == null) drafts?.clear(key)
        } catch (e: ProjectsException) {
            _state.update { it.copy(loading = false, loadFailed = it.base == null && draft == null, problem = e.message ?: "Couldn't load it. Try again.") }
        }
    }

    fun edit(text: String) {
        _state.update { it.copy(text = text, problem = if (it.loadFailed) it.problem else null, kept = null) }
        val s = _state.value
        // The draft remembers the version it was typed on, so a text the server changed meanwhile is noticed when it is opened again.
        if (s.dirty) drafts?.save(key, text, if (s.theirs != null || s.base == null) drafts?.load(key)?.version ?: s.base?.version else s.base?.version) else drafts?.clear(key)
    }

    /** True when saved. */
    suspend fun save(): Boolean {
        val s = _state.value
        if (s.saving || s.loading || s.theirs != null) return false
        _state.update { it.copy(saving = true, problem = null) }
        return try {
            val doc = write(s.text, s.base?.version ?: drafts?.load(key)?.version)
            // Typing went on while it saved: the field keeps what was typed, the base moves to what was saved.
            _state.update { it.copy(saving = false, base = doc.copy(text = s.text), restored = false, savedOnce = true) }
            if (_state.value.dirty) drafts?.save(key, _state.value.text, doc.version) else drafts?.clear(key)
            true
        } catch (e: ProjectsException) {
            val theirs = if (e.conflict) current(e) else null
            _state.update { it.copy(saving = false, theirs = theirs, refused = theirs != null, problem = if (theirs != null) null else if (e.conflict) "It changed on the server. Reload to see the new text; yours stays here." else (if (e.offline) "Couldn't save: no connection. Your text is kept on this phone." else (e.message ?: "Couldn't save.") + " Your text is kept on this phone.")) }
            false
        }
    }

    /** Keep mine: save it over the server's text, which is set aside on the phone. */
    suspend fun keepMine(): Boolean {
        val t = _state.value.theirs ?: return false
        _state.update { it.copy(base = t, theirs = null, refused = false) }
        drafts?.save(key, _state.value.text, t.version)
        val ok = save()
        if (ok) { drafts?.save("$key-aside", t.text, "saved"); _state.update { it.copy(setAside = t.text, kept = "mine") } }
        return ok
    }

    /** Keep the saved one. Mine is set aside on the phone. */
    fun useTheirs() {
        val t = _state.value.theirs ?: return
        val mine = _state.value.text
        drafts?.save("$key-aside", mine, "mine")
        _state.update { it.copy(setAside = mine, kept = "saved", text = t.text, base = t, theirs = null, restored = false, refused = false) }
        drafts?.clear(key)
    }

    /** The copy set aside by the last choice on this document, if any is still on the phone. */
    fun aside(): Doc? = drafts?.load("$key-aside")
    fun deleteAside() { drafts?.clear("$key-aside"); _state.update { it.copy(setAside = null, kept = null) } }

    /** Throw away what was typed and show the server's text again. */
    fun discard() {
        _state.update { it.copy(text = (it.theirs ?: it.base)?.text.orEmpty(), base = it.theirs ?: it.base, theirs = null, restored = false, problem = null, refused = false) }
        drafts?.clear(key)
    }

    /** The server says the text changed (a push). With nothing typed the new text simply loads; with typed text it is asked about. */
    suspend fun changedElsewhere(version: String?) {
        val s = _state.value
        if (s.loading || s.saving || s.base == null || version == null || version == s.base.version || s.theirs?.version == version) return
        try {
            val doc = read()
            _state.update { cur -> if (!cur.dirty) cur.copy(text = doc.text, base = doc, kept = null) else if (doc.version == cur.base?.version) cur else cur.copy(theirs = doc) }
        } catch (_: ProjectsException) {}
    }
}

package dev.dickey.hearth.data

import dev.dickey.hearth.model.Automation
import dev.dickey.hearth.model.BrainItem
import dev.dickey.hearth.model.Change
import dev.dickey.hearth.model.Fact
import dev.dickey.hearth.model.Note
import dev.dickey.hearth.model.Skill
import dev.dickey.hearth.model.Tell
import dev.dickey.hearth.net.BrainApi
import dev.dickey.hearth.net.BrainException
import dev.dickey.hearth.net.bool
import dev.dickey.hearth.net.str
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The brain screens talk to these interfaces only. The implementation is [ServerBrainRepository] (the server's /api/brain). */
interface BrainRepository<T : BrainItem> {
    val items: StateFlow<List<T>>
    /** Last problem from the server (a validation message, "Offline"), or null. */
    val error: StateFlow<String?>
    /** The server has given the list of this profile. Until then an empty [items] says nothing. */
    val loaded: StateFlow<Boolean>
    /** Why the list is not here: the first read failed. */
    val problem: StateFlow<String?>
    suspend fun refresh()
    /** The profile changed: drop what is held (it belongs to the other profile). */
    fun reset() {}
    /** Create with an id the server derives from the name. */
    suspend fun create(item: T)
    /** Create or update with this item's id. Used for edits, toggles and undo. */
    suspend fun upsert(item: T)
    suspend fun remove(id: String)
    fun dismissError()
}

interface MemoryRepository : BrainRepository<Fact>
interface SkillsRepository : BrainRepository<Skill>
interface AutomationsRepository : BrainRepository<Automation>
interface KnowledgeRepository : BrainRepository<Note>

/** How one kind maps to and from the wire. */
class Codec<T : BrainItem>(val kind: String, val decode: (JsonObject) -> T?, val encode: (T) -> JsonObject)

class ServerBrainRepository<T : BrainItem>(private val api: BrainApi, private val codec: Codec<T>) : BrainRepository<T> {
    private val _items = MutableStateFlow<List<T>>(emptyList())
    override val items: StateFlow<List<T>> = _items.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    override val error: StateFlow<String?> = _error.asStateFlow()

    private val _loaded = MutableStateFlow(false)
    override val loaded: StateFlow<Boolean> = _loaded.asStateFlow()
    private val _problem = MutableStateFlow<String?>(null)
    override val problem: StateFlow<String?> = _problem.asStateFlow()

    private suspend fun <R> guard(block: suspend () -> R): R? = try {
        block().also { _error.value = null }
    } catch (e: BrainException) { _error.value = e.message; null }

    override fun reset() { _loaded.value = false; _problem.value = null; _items.value = emptyList(); _error.value = null }

    override suspend fun refresh() {
        // Nothing to show yet: asking again is not a failure any more.
        if (!_loaded.value) { _problem.value = null; _error.value = null }
        if (guard { _items.value = api.list(codec.kind).mapNotNull(codec.decode); _loaded.value = true } != null) _problem.value = null
        else if (!_loaded.value) _problem.value = _error.value ?: "Offline"
    }

    override suspend fun create(item: T) {
        guard { api.create(codec.kind, codec.encode(item)).let(codec.decode) }?.let { saved -> _items.update { cur -> cur.filterNot { it.id == saved.id } + saved } }
    }

    override suspend fun upsert(item: T) {
        guard { api.put(codec.kind, item.id, codec.encode(item)).let(codec.decode) }?.let { saved ->
            _items.update { cur -> if (cur.any { it.id == saved.id }) cur.map { if (it.id == saved.id) saved else it } else cur + saved }
        }
    }

    override suspend fun remove(id: String) {
        val before = _items.value
        _items.update { cur -> cur.filterNot { it.id == id } }
        if (guard { api.delete(codec.kind, id) } == null) _items.value = before
    }

    override fun dismissError() { _error.value = null }
}

class ServerMemoryRepository(d: BrainRepository<Fact>) : MemoryRepository, BrainRepository<Fact> by d
class ServerSkillsRepository(d: BrainRepository<Skill>) : SkillsRepository, BrainRepository<Skill> by d
class ServerAutomationsRepository(d: BrainRepository<Automation>) : AutomationsRepository, BrainRepository<Automation> by d
class ServerKnowledgeRepository(d: BrainRepository<Note>) : KnowledgeRepository, BrainRepository<Note> by d

object BrainCodecs {
    private fun JsonObject.s(k: String) = str(k).orEmpty()

    val memory = Codec<Fact>("memory", { o ->
        val id = o.str("id") ?: return@Codec null
        val body = o.s("body")
        Fact(id, text = body.ifBlank { o.s("description") }.ifBlank { o.s("name") }, group = o.str("type") ?: "fact", name = o.s("name"), description = o.s("description"))
    }, { f ->
        buildJsonObject {
            put("name", f.name.ifBlank { nameFrom(f.text) }); put("body", f.text); put("type", f.group)
            // Blank makes the server take it from the first line of the body. The editor blanks it when the text changes.
            put("description", f.description)
        }
    })

    val skills = Codec<Skill>("skills", { o ->
        Skill(o.str("id") ?: return@Codec null, o.s("name"), o.s("description"), o.s("body"), o.bool("enabled") != false)
    }, { s -> buildJsonObject { put("name", s.name); put("description", s.description); put("body", s.body); put("enabled", s.enabled) } })

    val automations = Codec<Automation>("automations", { o ->
        val st = o.str("lastStatus")
        Automation(o.str("id") ?: return@Codec null, o.s("name"), o.s("whenText"), o.s("schedule"), o.s("prompt"), Tell.fromWire(o.str("tell")), o.bool("enabled") == true, st != null && st.startsWith("error"), o.str("chatId"),
            once = !o.str("once").isNullOrBlank(), done = o["done"].let { it != null && it !is kotlinx.serialization.json.JsonNull && (it as? kotlinx.serialization.json.JsonPrimitive)?.content != "false" }, remind = o.str("action") == "remind")
    }, { a ->
        buildJsonObject {
            put("name", a.name); put("prompt", a.prompt); put("enabled", a.enabled); put("tell", a.tell.wire)
            // A new automation has no schedule yet: leave it out so only valid cron is ever sent.
            if (a.schedule.isNotBlank()) put("schedule", a.schedule)
        }
    })

    val knowledge = Codec<Note>("knowledge", { o ->
        Note(o.str("id") ?: return@Codec null, o.s("name"), o.s("description"), o.s("body"))
    }, { n -> buildJsonObject { put("name", n.name); put("description", n.description); put("body", n.body) } })

    fun nameFrom(text: String): String = firstLine(text).take(60).ifBlank { "memory" }
    fun firstLine(text: String): String = text.trim().lineSequence().firstOrNull().orEmpty()

    fun change(o: JsonObject): Change? = Change(o.str("commit") ?: return null, o.s("date"), o.s("author"), o.s("message"))
}

/** The commit log of the brain, shown as "Recent changes". */
class ChangesRepository(private val api: BrainApi) {
    private val _items = MutableStateFlow<List<Change>>(emptyList())
    val items: StateFlow<List<Change>> = _items.asStateFlow()

    fun reset() { _items.value = emptyList() }
    suspend fun refresh() { try { _items.value = api.log(10).mapNotNull(BrainCodecs::change) } catch (_: BrainException) { } }

    /** Undo one change. Returns null on success, else one line for the screen. */
    suspend fun undo(commit: String): String? = try { api.revert(commit); null } catch (e: BrainException) { e.message }
}


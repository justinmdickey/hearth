package dev.dickey.hearth.feature.chat

import dev.dickey.hearth.net.asObj
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** What a step did, in kinds that can be counted. */
enum class Did { Command, Change, Read, Look, Web, Other }

/** A part of a step that is opened. [name]: what it is headed with. */
sealed interface StepPart {
    /** All of it, for Copy. */
    val copy: String
    data class Words(val name: String, override val copy: String) : StepPart
    /** What a file lost and got. */
    data class Change(val file: String?, val lines: List<DiffLine>) : StepPart { override val copy get() = lines.joinToString("\n") { it.text } }
}

/** One item of the list in the steps sheet. A step that is opened is many of them, so that only what is on screen is drawn. */
sealed interface StepCell {
    /** The step or note it belongs to. */
    val item: String
    data class Step(val step: StepItem, val open: Boolean) : StepCell { override val item get() = step.key }
    data class Sub(override val item: String, val status: SubagentStatus) : StepCell
    data class Note(val note: AssistantItem) : StepCell { override val item get() = note.key }
    data class Unnamed(override val item: String, val count: Int) : StepCell
    /** The words of a thought. */
    data class Thought(val step: StepItem) : StepCell { override val item get() = step.key }
    data class PartHead(override val item: String, val n: Int, val part: StepPart) : StepCell
    /** [last]: nothing of this part comes after it. */
    data class PartLines(override val item: String, val n: Int, val piece: Int, val lines: List<DiffLine>, val change: Boolean, val last: Boolean) : StepCell
    data class ShowAll(override val item: String, val n: Int) : StepCell
    data class Empty(override val item: String, val words: String) : StepCell
}

/** The steps that are open: the work they belong to as it was last seen, and where to land in it. */
data class StepsOpen(val group: Row.Working, val at: String? = null, /** The place is a step to open. */ val unfold: Boolean = false, /** One opening of the sheet, however its work goes on. */ val id: Any = Any()) {
    /** The same sheet; its work went on. */
    fun next(now: Row.Working) = copy(group = now)
}

/** The line for a stretch of work and the sheet with its steps, in the words the desktop uses (its `work.rs` and `steps.rs`). */
object StepsLogic {
    const val TITLE = "Steps"
    private const val LIVE_THOUGHT = "k:live"
    /** The words of the banner over the chat. */
    const val WAITS = "Waiting for you"
    /** So much of a part is drawn at first. Copy always takes all of it. */
    const val LINES = 200
    const val LETTERS = 20_000
    /** So much of it is one item of the list. */
    private const val PIECE_LINES = 50
    private const val PIECE_LETTERS = 5_000

    fun callId(item: ChatItem) = item.key.removePrefix("t:")
    fun counts(item: ChatItem) = item is StepItem && item.kind != StepKind.Thought

    private val webSearch = setOf("web_search", "websearch")
    private fun name(s: StepItem) = s.toolName.trim().lowercase()
    private fun args(s: StepItem): JsonObject? = parseObject(s.input)
    private fun JsonObject?.any(vararg keys: String): String? = this?.let { o -> keys.firstNotNullOfOrNull { k -> (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.content } }?.takeIf { it.isNotBlank() }

    fun did(s: StepItem): Did = when (name(s)) {
        "bash", "shell", "exec" -> Did.Command
        "write", "write_file", "edit", "multiedit", "edit_file" -> Did.Change
        "read", "read_file" -> Did.Read
        "grep", "find", "glob", "search", "ls" -> Did.Look
        "web_search", "websearch", "web_fetch", "webfetch", "fetch" -> Did.Web
        else -> Did.Other
    }

    fun file(s: StepItem): String? = args(s).any("path", "file_path", "file")
    private fun fileName(path: String) = path.trimEnd('/').substringAfterLast('/')
    private fun host(url: String) = url.substringAfter("://").split('/', '?', '#').first().removePrefix("www.")
    private fun short(s: String, max: Int): String = s.lineSequence().first().trim().let { l -> if (l.length > max) cut(l, max).trimEnd() + "\u2026" else l }
    /** Never half of a letter that is two. */
    private fun cut(s: String, max: Int): String = if (s.length <= max) s else s.substring(0, if (Character.isHighSurrogate(s[max - 1])) max - 1 else max)

    /** All of a command, as it ran. */
    fun command(s: StepItem): String? = if (did(s) != Did.Command) null else (args(s).let { a -> if (a == null) s.input.takeIf { it.isNotBlank() } else a.any("command", "cmd") })?.trimEnd()

    private val runs = listOf("cargo test", "npm test", "npm run test", "pnpm test", "yarn test", "bun test", "go test", "pytest", "python -m pytest", "python3 -m pytest", "make test", "./gradlew test")
    /** A command that is nothing but a run of tests, after a change of folder at most. */
    private fun tests(command: String): Boolean {
        val all = command.trim()
        val c = if (!all.startsWith("cd ")) all else when { "&&" in all -> all.substringAfter("&&").trim(); '\n' in all -> all.substringAfter('\n').trim(); else -> all }
        return c.none { it in "\n;&|" } && runs.any { r -> c == r || c.startsWith("$r ") }
    }

    /** What a step did, or is doing: never the tool's own name when a plain word exists. */
    fun line(s: StepItem): String {
        val now = s.status == StepStatus.Running; val a = args(s)
        fun pick(doing: String, done: String) = if (now) doing else done
        fun with(verb: String, what: String?) = if (what.isNullOrEmpty()) verb else "$verb $what"
        val path = a.any("path", "file_path", "file")?.let(::fileName)
        return when (name(s)) {
            "thinking" -> pick("Thinking", "Thought")
            "bash", "shell", "exec" -> if (command(s)?.let(::tests) == true) pick("Running tests", "Ran tests") else pick("Running a command", "Ran a command")
            "read", "read_file" -> with(pick("Reading", "Read"), path)
            "write", "write_file" -> with(pick("Writing", "Wrote"), path)
            "edit", "multiedit", "edit_file" -> with(pick("Editing", "Edited"), path)
            "grep", "find", "glob", "search" -> with(pick("Searching", "Searched"), a.any("pattern", "query", "glob")?.let { "\u00b7 " + short(it, 40) })
            "ls" -> pick("Listing files", "Listed files")
            "web_search", "websearch" -> with(pick("Searching the web", "Searched the web"), a.any("query", "q")?.let { "\u00b7 " + short(it, 40) })
            "web_fetch", "webfetch", "fetch" -> with(pick("Reading", "Read"), a.any("url")?.let(::host))
            "task", "agent", "subagent" -> pick("Working with a subagent", "Worked with a subagent")
            else -> s.toolName.replace('_', ' ').replace('-', ' ').trim().let { w -> if (w.isEmpty() || s.nameless) pick("Working", "Worked") else capital(w) }
        }
    }

    /** The title of its row: what was searched for on the web stands under it, and only there. */
    fun rowTitle(s: StepItem): String = if (name(s) in webSearch) title(s.copy(input = "")) else title(s)

    /** What it did, and how it ended. */
    fun title(s: StepItem): String = ApprovalText.visible(line(s)) + when (s.status) { StepStatus.Failed -> " \u00b7 failed"; StepStatus.Stopped -> " \u00b7 stopped"; else -> "" }

    /** The line under a step's title: what it was about, or nothing. */
    fun about(s: StepItem): String? {
        if (s.kind == StepKind.Thought) return null
        val a = args(s)
        val what = when (did(s)) {
            // Where it ran says less than what ran.
            Did.Command -> command(s)?.let { c -> if (c.startsWith("cd ") && c.substringAfter('\n', "").isNotBlank()) c.substringAfter('\n') else c }
            Did.Change, Did.Read -> a.any("path", "file_path", "file", "url")
            Did.Look -> a.any("path", "glob")
            Did.Web -> a.any("url", "query", "q")
            Did.Other -> a?.values?.firstNotNullOfOrNull { v -> (v as? JsonPrimitive)?.takeIf { it.isString }?.content }
        }
        return what?.let { ApprovalText.visible(short(it, 200)) }?.ifEmpty { null }
    }

    private val pretty = kotlinx.serialization.json.Json { prettyPrint = true; prettyPrintIndent = "  " }

    /** Everything there is to say about a step, whole. */
    fun parts(s: StepItem): List<StepPart> {
        val a = args(s); val out = ArrayList<StepPart>()
        when (did(s)) {
            Did.Command -> command(s)?.let { out += StepPart.Words("Command", it) }
            Did.Change -> {
                val edits = (a?.get("edits") as? JsonArray)?.mapNotNull { it.asObj() } ?: listOfNotNull(a)
                val lines = ArrayList<DiffLine>()
                for (e in edits) {
                    val old = listOf("oldText", "old_string", "old_text").firstNotNullOfOrNull { e.str(it) } ?: continue
                    val new = listOf("newText", "new_string", "new_text").firstNotNullOfOrNull { e.str(it) } ?: continue
                    if (lines.isNotEmpty()) lines += DiffLine(DiffKind.Hunk, "\u2026")
                    lines += changed(old, new)
                }
                val text = a.any("content", "text")
                if (lines.isNotEmpty()) out += StepPart.Change(file(s)?.let(::fileName), lines)
                else if (text != null) out += StepPart.Words("Written", text)
            }
            Did.Read, Did.Look, Did.Web -> {}
            Did.Other -> if (a == null && s.input.isNotBlank()) out += StepPart.Words("Asked", s.input) else if (!a.isNullOrEmpty()) out += StepPart.Words("Asked", pretty.encodeToString(JsonObject.serializer(), a))
        }
        s.output?.takeIf { it.isNotBlank() }?.let { out += StepPart.Words("Output", it.trimEnd()) }
        return out
    }

    private fun textLines(s: String): List<String> = s.lines().let { if (it.size > 1 && it.last().isEmpty()) it.dropLast(1) else it }.let { if (it == listOf("")) emptyList() else it }

    /** The lines of one replacement: what both texts begin and end with stands once. */
    fun changed(old: String, new: String): List<DiffLine> {
        val a = textLines(old); val b = textLines(new)
        var start = 0
        while (start < a.size && start < b.size && a[start] == b[start]) start++
        var end = 0
        while (end < a.size - start && end < b.size - start && a[a.size - 1 - end] == b[b.size - 1 - end]) end++
        fun of(sign: String, kind: DiffKind, l: List<String>) = l.map { DiffLine(kind, sign + it) }
        return of(" ", DiffKind.Context, a.subList(0, start)) + of("-", DiffKind.Del, a.subList(start, a.size - end)) + of("+", DiffKind.Add, b.subList(start, b.size - end)) + of(" ", DiffKind.Context, a.subList(a.size - end, a.size))
    }

    /** The lines of a part as they are drawn. A command keeps every sign it holds; in an output a carriage return only ends a line. */
    private fun drawn(p: StepPart): List<DiffLine> = when (p) {
        is StepPart.Change -> p.lines
        is StepPart.Words -> (if (p.name == "Output") p.copy.lines() else p.copy.split('\n')).map { DiffLine(DiffKind.Context, it) }
    }

    /** [lines] in pieces small enough for one item of a list; a line longer than that goes on in the next. */
    fun pieces(lines: List<DiffLine>): List<List<DiffLine>> {
        val out = ArrayList<List<DiffLine>>(); var now = ArrayList<DiffLine>(); var letters = 0
        fun add(l: DiffLine) {
            if (now.isNotEmpty() && (now.size == PIECE_LINES || letters + l.text.length > PIECE_LETTERS)) { out += now; now = ArrayList(); letters = 0 }
            now.add(l); letters += l.text.length
        }
        for (l in lines) { var rest = l.text; do { val first = cut(rest, PIECE_LETTERS); add(DiffLine(l.kind, first)); rest = rest.substring(first.length) } while (rest.isNotEmpty()) }
        if (now.isNotEmpty()) out += now
        return out
    }

    /** The start of a very long part, or null when it is drawn whole. */
    fun firstPart(lines: List<DiffLine>): List<DiffLine>? {
        var letters = 0; val out = ArrayList<DiffLine>()
        for (l in lines) {
            if (out.size == LINES || letters >= LETTERS) return out
            if (letters + l.text.length > LETTERS) return out + DiffLine(l.kind, cut(l.text, LETTERS - letters))
            out += l; letters += l.text.length + 1
        }
        return null
    }

    /** The key of a part that is shown whole. */
    fun whole(item: String, n: Int) = "$item#$n"

    /** What the sheet lists. [open]: the steps that are unfolded; [all]: the parts shown whole ([whole]). */
    fun cells(g: Row.Working, open: Set<String> = emptySet(), all: Set<String> = emptySet()): List<StepCell> = ChatLogic.cardRows(g.items).flatMap { row ->
        when (row) {
            is CardRow.Unnamed -> listOf(StepCell.Unnamed(row.key, row.count))
            is CardRow.One -> when (val it = row.item) {
                is AssistantItem -> listOf(StepCell.Note(it))
                is StepItem -> {
                    val sub = g.subs[callId(it)]
                    if (sub != null) listOf(StepCell.Sub(it.key, sub))
                    else if (it.key !in open) listOf(StepCell.Step(it, false))
                    else listOf(StepCell.Step(it, true)) + inside(it, all)
                }
                else -> emptyList()
            }
        }
    }

    private fun inside(s: StepItem, all: Set<String>): List<StepCell> {
        if (s.kind == StepKind.Thought) return listOf(if (s.output.isNullOrBlank()) StepCell.Empty(s.key, "No details") else StepCell.Thought(s))
        val out = ArrayList<StepCell>(); val parts = parts(s)
        parts.forEachIndexed { n, p ->
            val lines = drawn(p); val first = if (whole(s.key, n) in all) null else firstPart(lines)
            out += StepCell.PartHead(s.key, n, p)
            val pieces = pieces(first ?: lines)
            pieces.forEachIndexed { i, l -> out += StepCell.PartLines(s.key, n, i, l, p is StepPart.Change, i == pieces.lastIndex) }
            if (first != null) out += StepCell.ShowAll(s.key, n)
        }
        if (parts.none { it is StepPart.Words && it.name == "Output" }) out += StepCell.Empty(s.key, if (s.status == StepStatus.Running) "No output yet" else "No output")
        return out
    }

    // ---- the line ----

    private fun atWork(sub: SubagentStatus) = sub.state == SubagentState.Queued || sub.state == SubagentState.Running
    fun atWork(item: ChatItem, subs: Map<String, SubagentStatus>): Boolean = item is StepItem && (subs[callId(item)]?.let(::atWork) ?: (item.kind != StepKind.Thought && item.status == StepStatus.Running))
    private fun failed(item: ChatItem, subs: Map<String, SubagentStatus>) = item is StepItem && (subs[callId(item)]?.let { it.state == SubagentState.Failed } ?: (item.status == StepStatus.Failed))

    /** The keys of the steps that failed, in order. */
    fun failures(g: Row.Working): List<String> = g.items.filter { failed(it, g.subs) }.map { it.key }
    fun errors(g: Row.Working): String? = failures(g).size.let { if (it > 0) "$it failed" else null }

    /** The subagents at work: their cards stay in the chat. */
    fun going(g: Row.Working): List<SubagentStatus> = if (g.state != WorkState.Live) emptyList() else g.items.mapNotNull { g.subs[callId(it)] }.filter(::atWork)

    /** What happens now, or what was done: "Running tests · step 7", "Ran 6 commands, changed 2 files". */
    fun says(g: Row.Working): String {
        val steps = g.items.filter(::counts).map { it as StepItem }
        if (g.state == WorkState.Live) {
            val all = g.before + steps.size
            if (all == 0) return if (g.steps.any { it.status == StepStatus.Running }) "Thinking" else "Working"
            val subs = going(g).size
            val now = if (subs > 0) "Working with " + ChatLogic.plural(subs, "subagent") else steps.lastOrNull { atWork(it, g.subs) }?.let { ApprovalText.visible(line(it)) } ?: "Working"
            return "$now \u00b7 step $all"
        }
        if (steps.isEmpty()) return "Thought"
        // Never more than what is known to have ended.
        val done = steps.filter { callId(it) !in g.subs && it.status != StepStatus.Running && it.status != StepStatus.Stopped }
        fun n(d: Did) = done.count { did(it) == d }
        fun files(d: Did) = done.filter { did(it) == d && it.status != StepStatus.Failed }.map(::file).toSet().size
        val subs = steps.count { callId(it) in g.subs }
        val said = listOf(
            n(Did.Command).let { it to "ran " + ChatLogic.plural(it, "command") }, files(Did.Change).let { it to "changed " + ChatLogic.plural(it, "file") },
            subs to "asked " + ChatLogic.plural(subs, "subagent"), files(Did.Read).let { it to "read " + ChatLogic.plural(it, "file") },
            n(Did.Look) to "searched files", n(Did.Web) to "looked on the web", n(Did.Other).let { it to "used " + ChatLogic.plural(it, "tool") },
        ).filter { it.first > 0 }.take(3).joinToString(", ") { it.second }
        return if (said.isEmpty()) ChatLogic.workingLabel(g.state) + " \u00b7 " + ChatLogic.plural(steps.size, "step") else capital(said)
    }

    /** How long finished work took, from its first step to its last. */
    fun took(g: Row.Working): String? {
        val steps = g.items.filter { counts(it) && callId(it) !in g.subs }.map { it as StepItem }
        // An end that is not known would make it look shorter than it was.
        if (g.state != WorkState.Done || steps.lastOrNull()?.endedAt == null) return null
        return lasted(steps.mapNotNull { it.endedAt }.max() - (steps.mapNotNull { it.startedAt }.minOrNull() ?: return null))
    }

    fun took(s: StepItem): String? = lasted((s.endedAt ?: return null) - (s.startedAt ?: return null))

    /** "Ran 10 commands, changed 3 files · 2 min 19 s". */
    fun headline(g: Row.Working): String = says(g) + (took(g)?.let { "\u00a0\u00b7 $it" } ?: "")   // the dot never starts a line

    /** "9 s", "2 min 14 s", "1 h 5 min"; nothing below a second. */
    fun lasted(ms: Long): String? {
        val s = ms / 1000; val sp = '\u00a0'
        return when {
            s <= 0 -> null
            s < 60 -> "$s${sp}s"
            s < 3600 -> "${s / 60}${sp}min" + if (s % 60 == 0L) "" else "$sp${s % 60}${sp}s"
            else -> "${s / 3600}${sp}h" + if (s % 3600 < 60) "" else "$sp${s % 3600 / 60}${sp}min"
        }
    }

    private fun capital(s: String) = s.replaceFirstChar { it.uppercase() }

    // ---- the sheet stays with its work ----

    /**
     * The work [was] as the chat has it now: it went on, or became a part of the work above it when what stood between them turned out to be
     * a note. Its first step may have got another key (a thought gets its own once it is stored). Null: the chat has it no more.
     */
    fun follow(was: Row.Working, rows: List<Row>): Row.Working? {
        val all = rows.filterIsInstance<Row.Working>()
        all.firstOrNull { it.key == was.key }?.let { return it }
        for (i in was.items) all.firstOrNull { w -> w.items.any { it.key == i.key } }?.let { return it }
        // Only a thought still being written is ever stored under another key; anything else that is gone belongs to another chat.
        return if (was.state == WorkState.Live && was.items.all { it.key == LIVE_THOUGHT }) all.lastOrNull()?.takeIf { it.state == WorkState.Live } else null
    }
}

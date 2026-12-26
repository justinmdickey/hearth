package dev.dickey.hearth.feature.chat

import dev.dickey.hearth.model.ApprovalCard

/** What the transcript list draws, in order. */
sealed interface Row {
    val key: String
    data class Message(val item: ChatItem) : Row { override val key get() = item.key }
    /**
     * A run of work: steps (thinking and tool calls) plus any intermediate assistant messages between them,
     * one line in the chat; its steps open in a sheet ([StepsLogic]). The opening ack (text before the first step) and the final
     * reply (text after the last step) stay as plain messages outside the group.
     * [before]: steps of the same turn in the lines above this one. [subs]: what is known of its subagents, by tool call id.
     */
    data class Working(override val key: String, val items: List<ChatItem>, val state: WorkState = WorkState.Done, val before: Int = 0, val subs: Map<String, SubagentStatus> = emptyMap()) : Row {
        val steps: List<StepItem> get() = items.filterIsInstance<StepItem>()
    }
    /** One quiet grey line that is not a message: "Stopped", "Ended without a reply". */
    data class Note(override val key: String, val text: String) : Row
    /** The start of the conversation after /new (or the very first launch). [time] is epoch ms of the first message, or null. */
    data class Fresh(val time: Long?, override val key: String = "fresh") : Row
    /** A topic before the current one, folded to one line: "Earlier: <title>". Tap opens it. */
    data class Earlier(val title: String, val open: Boolean, override val key: String) : Row
    /** Older topics exist: "Show older topics". */
    data class MoreEarlier(override val key: String = "more-earlier") : Row
    /** One line over the turns of a Live session: "Live · 3 min". */
    data class Live(val minutes: Int, override val key: String = "live:$minutes") : Row
    data class Away(override val key: String = "away") : Row
    data class Approval(val card: ApprovalCard) : Row { override val key get() = "apr:${card.id}" }
    /** What the agent asked and waits for, at the end of the chat. */
    data class Ask(val card: QuestionCard) : Row { override val key get() = "qst:${card.q.id}" }
    /** The assistant gave Home another layout in the work above this: what it did, with Undo. */
    data class HomeChanged(override val key: String, val change: dev.dickey.hearth.feature.home.LayoutChange) : Row
    /** The assistant made a live card in the work above this and did not put it in its answer. */
    data class LiveCard(override val key: String, val made: dev.dickey.hearth.feature.live.MadeCard) : Row
    data class Queued(val index: Int, val text: String) : Row { override val key get() = "queued:$index" }
}

/** What is known about a run of work: still going, finished, or (a saved copy, the connection is down) not known. */
enum class WorkState { Live, Unknown, Done }

/** One line of the steps of some work. */
sealed interface CardRow {
    data class One(val item: ChatItem) : CardRow
    /** Steps whose name and input were never stored (older Claude Code chats), folded into one line. */
    data class Unnamed(val key: String, val count: Int) : CardRow
}

object ChatLogic {
    /** Assistant text this long or longer is an answer, never a note among the steps. */
    const val FOLD_MAX = 300
    const val STOPPED = "Stopped"
    /** Queue rows from this index up are messages a Stop left unsent ([Transcript.unsent], index minus this = its number); below 1000 they wait, from 1000 they are the offline outbox. */
    const val UNSENT_ROW = 2000
    const val NO_REPLY = "Ended without a reply"

    fun rows(t: Transcript, awayKey: String?, expanded: Set<String> = emptySet(), history: List<Transcript> = emptyList(), approvals: List<ApprovalCard> = emptyList(), freshAt: Long? = null, liveMarks: List<LiveMark> = emptyList(), titles: List<String> = emptyList(), more: Boolean = false, stale: Boolean = false, questions: List<QuestionCard> = emptyList()): List<Row> =
        (if (more) listOf(Row.MoreEarlier()) else emptyList()) +
        history.flatMapIndexed { n, h ->
            if (titles.size != history.size) segment(h, null, "fresh:h$n", queue = false)
            else { val open = "earlier:$n" in expanded; listOf<Row>(Row.Earlier(titles[n], open, "earlier:$n")) + (if (open) segment(h, null, "fresh:h$n", queue = false) else emptyList()) }
        } + segment(t, awayKey, "fresh", queue = true, approvals = approvals, marks = liveMarks, stale = stale, asks = questions.isNotEmpty()) +
            // Right after /new the new conversation has nothing yet, but the line must be there: it is how /new is seen.
            (if (history.isNotEmpty() && t.items.isEmpty()) listOf(Row.Fresh(freshAt, "fresh")) else emptyList()) +
            approvals.filter { a -> a.after == null || t.items.none { it.key == a.after } }.map { Row.Approval(it) } +
            questions.map { Row.Ask(it) }

    /** Where a message is: in a row, among the steps of the work in a row, in something that has to be opened first ([Fold]), or in an older version of a message. */
    sealed interface Place {
        data class At(val row: Int) : Place
        data class Step(val row: Int, val item: String) : Place
        data class Fold(val key: String) : Place
        data class Version(val of: UserItem, val n: Int) : Place
    }
    private val ChatItem.entry get() = when (this) { is UserItem -> entryId; is AssistantItem -> entryId; else -> null }
    /** [parts]: what stands above in folded rows (a chat that changed engine). Null: not in this chat, as far as it is loaded. */
    fun place(entry: String, rows: List<Row>, expanded: Set<String>, parts: List<Transcript> = emptyList(), rewinds: Map<String, Rewind> = emptyMap()): Place? {
        rows.forEachIndexed { i, r ->
            if (r is Row.Message && r.item.entry == entry) return Place.At(i)
            if (r is Row.Working) r.items.firstOrNull { it.entry == entry }?.let { return Place.Step(i, it.key) }
        }
        parts.forEachIndexed { n, t -> if ("earlier:$n" !in expanded && t.items.any { it.entry == entry }) return Place.Fold("earlier:$n") }
        if (rewinds.isNotEmpty()) for (r in rows) {
            val m = (r as? Row.Message)?.item as? UserItem ?: continue
            val n = AgainLogic.older(m, rewinds).indexOfFirst { v -> v.any { it.entry == entry } }
            if (n >= 0) return Place.Version(m, n)
        }
        return null
    }

    /**
     * Keys of the assistant texts that may sit among the steps: short notes between steps. An answer never does:
     * the last text of a turn, anything of [FOLD_MAX] characters or more, and a text the server says ended the turn all stay outside.
     * Older Claude Code turns marked every text as the end of the turn; there (told by steps with no name, or by three such
     * texts with work after them) only the length decides.
     */
    fun folded(items: List<ChatItem>): Set<String> {
        val out = HashSet<String>()
        var a = 0
        while (a < items.size) {
            var b = a
            while (b < items.size && (b == a || (items[b] !is UserItem && items[b] !is CompactItem))) b++
            val turn = items.subList(a, b)
            val lastStep = turn.indexOfLast { it is StepItem }
            val texts = turn.withIndex().filter { (_, it) -> it is AssistantItem && it.text.isNotBlank() && it.error == null }
            val lastText = texts.lastOrNull()?.index ?: -1
            val mid = texts.filter { (i, _) -> i < lastStep && i != lastText }
            val legacy = turn.any { it is StepItem && it.nameless } || mid.count { (_, it) -> (it as AssistantItem).stop == "stop" } >= 3
            mid.forEach { (_, it) ->
                it as AssistantItem
                if (!it.streaming && it.text.length < FOLD_MAX && !dev.dickey.hearth.feature.live.ChatCardsLogic.mentions(it.text) && (legacy || it.stop != "stop")) out += it.key
            }
            a = b
        }
        return out
    }

    private fun segment(t: Transcript, awayKey: String?, freshKey: String, queue: Boolean, approvals: List<ApprovalCard> = emptyList(), marks: List<LiveMark> = emptyList(), stale: Boolean = false, asks: Boolean = false): List<Row> {
        val out = ArrayList<Row>()
        fun cards(vararg keys: String) { approvals.filter { it.after != null && it.after in keys }.forEach { out += Row.Approval(it) } }
        var i = 0
        val items = t.items
        val fold = folded(items)
        val loose = dev.dickey.hearth.feature.live.ChatCardsLogic.loose(items, going = t.running || t.subagentsLeft > 0, stale = stale)
        var stopNoted = false
        if (items.isNotEmpty()) out += Row.Fresh(items.firstNotNullOfOrNull { it.key.substringAfter(":", "").substringBefore(":").toLongOrNull() }, freshKey)
        while (i < items.size) {
            val it = items[i]
            marks.firstOrNull { m -> m.index == i }?.let { m -> out += Row.Live(m.minutes, "live:${m.index}") }
            if (it.key == awayKey) out += Row.Away()
            if (it is StepItem) {
                // A run of work: steps, plus the short notes between them. Answers stay outside (see [folded]).
                var j = i
                while (j < items.size) {
                    val next = items[j]
                    if (next is StepItem && (j == i || next.key != awayKey)) j++
                    else if (next is AssistantItem && j > i && next.key != awayKey && next.key in fold) j++
                    else break
                }
                val run = items.subList(i, j)
                val groupKey = "working:${run.first().key}"
                // A saved copy cannot say whether work that reaches its end, or was still going, has finished.
                // Nor is work that was cut off "done".
                val subs = if (t.subagentStatuses.isEmpty()) emptyMap() else run.mapNotNull { s -> t.subagentStatuses[StepsLogic.callId(s)]?.takeIf(SubagentCardLogic::renderable) }.associateBy { it.callId }
                val cut = run.any { s -> s is StepItem && s.status == StepStatus.Stopped && StepsLogic.callId(s) !in subs }
                val state = if (cut || run.any { s -> StepsLogic.atWork(s, subs) } || (stale && j == items.size)) WorkState.Unknown else WorkState.Done
                val before = out.takeLastWhile { r -> (r as? Row.Message)?.item !is UserItem }.sumOf { r -> if (r is Row.Working) r.items.count(StepsLogic::counts) else 0 }
                out += Row.Working(groupKey, run, state, before, subs)
                // What waits for Allow or Deny stands in the chat, never only among the steps.
                cards(*run.map { it.key }.toTypedArray())
                run.lastOrNull { s -> (s as? StepItem)?.layout != null }?.let { s -> out += Row.HomeChanged("home:${s.key}", (s as StepItem).layout!!) }
                run.forEach { s -> loose[s.key]?.let { made -> out += Row.LiveCard("live:${made.id}:${s.key}", made) } }
                i = j
                continue
            }
            if (it is UserItem || it is CompactItem) stopNoted = false
            if (it is AssistantItem && it.stopMark) {
                // One "Stopped" line for a stopped turn, however many marks it left.
                if (!stopNoted) out += Row.Note(it.key, STOPPED)
                stopNoted = true
            } else out += Row.Message(it)
            cards(it.key)
            i++
        }
        // The work right before a "Stopped" line was stopped, not finished.
        out.indices.filter { (out[it] as? Row.Note)?.text == STOPPED }.forEach { n ->
            val w = (n - 1 downTo 0).firstOrNull { out[it] is Row.Working || (out[it] as? Row.Message)?.item is UserItem }
            if (w != null) (out[w] as? Row.Working)?.let { out[w] = it.copy(state = WorkState.Unknown) }
        }
        if (queue && !stale) {
            val lastWork = out.indexOfLast { it is Row.Working }
            val userAfter = lastWork >= 0 && out.drop(lastWork + 1).any { it is Row.Message && it.item is UserItem }
            // The run is live, or paused while a subagent of this work goes on: its newest line says so.
            if (lastWork >= 0 && !userAfter) (out[lastWork] as Row.Working).let { w -> if (t.running || (t.subagentsLeft > 0 && w.items.any { StepsLogic.atWork(it, w.subs) })) out[lastWork] = w.copy(state = WorkState.Live) }
            // Something still waiting for Allow or Deny, or for an answer, is not an ending.
            if (!t.running && !asks && items.isNotEmpty() && approvals.none { it.status == dev.dickey.hearth.model.ApprovalStatus.Pending }) (if (t.subagentsLeft > 0) waitingLine(t.subagentsLeft) else tailNote(items))?.let { out += Row.Note("ended:${items.last().key}", it) }
        }
        if (queue) t.queueTexts().forEachIndexed { n, q -> out += Row.Queued(n, q) }
        if (queue) t.unsent.forEach { out += Row.Queued(UNSENT_ROW + it.n, it.words) }
        return out
    }

    /**
     * The line under a finished last turn that did work and then said nothing (no text and no error after its last step):
     * "Stopped" when a step was cut off, else "Ended without a reply". Null when the turn has its reply, or already says it was stopped.
     */
    fun tailNote(items: List<ChatItem>): String? {
        val from = items.indexOfLast { it is UserItem || it is CompactItem } + 1
        val turn = items.subList(from, items.size)
        val lastStep = turn.indexOfLast { it is StepItem }
        if (lastStep < 0) return null
        if (turn.any { it is AssistantItem && it.stopMark }) return null
        if (turn.drop(lastStep + 1).any { it is AssistantItem && (it.text.isNotBlank() || it.error != null) }) return null
        return if (turn.any { it is StepItem && it.status == StepStatus.Stopped }) STOPPED else NO_REPLY
    }

    /** The run paused with subagents still working: it goes on by itself when they finish. */
    fun waitingLine(n: Int): String = "Waiting for " + plural(n, "subagent") + " to finish"

    /** The row with Copy, Retry and Read aloud under it: the newest text, but none of a turn that still goes on. -1: none. */
    fun actionsAt(rows: List<Row>, going: Boolean): Int {
        val at = rows.indexOfLast { it is Row.Message && it.item is AssistantItem }
        return if (going && rows.drop(at + 1).none { it is Row.Message && it.item is UserItem }) -1 else at
    }

    /** What work is called when nothing else can be said of it: "Working" only while the run is live, "Work" when that is not known, "Work done" after. */
    fun workingLabel(state: WorkState): String = when (state) { WorkState.Live -> "Working"; WorkState.Unknown -> "Work"; WorkState.Done -> "Work done" }

    fun plural(n: Int, word: String): String = if (n == 1) "1 $word" else "$n ${word}s"

    /**
     * The steps of some work, in order. Steps with no name fold into one line each run, but not one that failed.
     */
    fun cardRows(items: List<ChatItem>): List<CardRow> {
        val rows = ArrayList<CardRow>()
        var i = 0
        while (i < items.size) {
            val it = items[i]
            fun folds(c: ChatItem) = c is StepItem && c.nameless && c.status != StepStatus.Running && c.status != StepStatus.Failed
            if (folds(it)) {
                var j = i
                while (j < items.size && folds(items[j])) j++
                rows += CardRow.Unnamed(it.key, j - i)
                i = j
            } else { rows += CardRow.One(it); i++ }
        }
        return rows
    }

    fun unnamedLine(count: Int): String = plural(count, "earlier step") + " · details weren't saved"

    /** "42 tok/s · 1,240 tokens in 29s" for the line under the last reply. The time is the writing alone, so the three agree. */
    fun lastRunLine(run: LastRun): String =
        "${run.tokPerSec} tok/s · ${"%,d".format(java.util.Locale.US, run.tokens)} tokens in ${if (run.tenths < 100) "${run.tenths / 10}.${run.tenths % 10}" else "${(run.tenths + 5) / 10}"}s"

    /** The line of a run ("Working · 13 s", and maybe what it does) while the model writes, the longest first: the line takes the first that fits. */
    fun speedLines(line: String, tokPerSec: Int): List<String> {
        val speed = "~$tokPerSec tok/s"
        val (what, time) = line.split(" · ").let { it[0] to it.getOrNull(1) }
        return listOfNotNull(listOfNotNull(what, time, speed).joinToString(" · "), time?.let { "$it · $speed" }, speed)
    }

    /** Index to scroll to when the chat opens: the away divider if there is one, else the bottom. */
    fun openIndex(rows: List<Row>): Int = rows.indexOfFirst { it is Row.Away }.takeIf { it >= 0 } ?: (rows.size - 1).coerceAtLeast(0)

    enum class Ring { None, Calm, Amber, Red }

    /** The ring's colour step: calm up to 70 %, amber 70–90 %, red above 90 %. None when the server has no number. */
    fun ringLevel(u: ContextUsage?): Ring = when {
        u?.percent == null -> Ring.None
        u.percent > 90 -> Ring.Red
        u.percent >= 70 -> Ring.Amber
        else -> Ring.Calm
    }

    /** "12,400 of 200,000 tokens used", or what is known. */
    fun usageLine(u: ContextUsage?): String = when {
        u?.tokens != null && u.maxTokens != null -> "%,d of %,d tokens used".format(u.tokens, u.maxTokens)
        u?.percent != null -> "%.0f%% of the context used".format(u.percent)
        else -> "Context use isn't known yet"
    }

    /** 6.3K, 262K, 1.2M. */
    fun shortTokens(n: Long): String = when { n >= 1_000_000 -> "%.1fM".format(n / 1_000_000.0); n >= 10_000 -> "%.0fK".format(n / 1000.0); n >= 1000 -> "%.1fK".format(n / 1000.0); else -> n.toString() }.replace(".0M", "M").replace(".0K", "K")
    fun tokensLine(u: ContextUsage?): String = when {
        u?.tokens != null && u.maxTokens != null -> shortTokens(u.tokens) + " of " + shortTokens(u.maxTokens) + " tokens"
        u?.tokens != null -> shortTokens(u.tokens) + " tokens"
        else -> "Not known yet"
    }
    /** The context bar: each part as a share of the bar, plus the free rest. */
    data class Bar(val parts: List<Pair<String, Float>>, val free: Float, val freeTokens: Long?)

    /** With a known window the bar is the whole window (parts / maxTokens, the remainder free); without one the parts fill it, as before. */
    fun barSegments(breakdown: List<Pair<String, Long>>, maxTokens: Long?): Bar {
        val parts = breakdown.filter { it.second > 0 }
        val used = parts.sumOf { it.second }
        if (parts.isEmpty()) return Bar(emptyList(), 0f, null)
        if (maxTokens == null || maxTokens <= 0) return Bar(parts.map { it.first to it.second.toFloat() / used }, 0f, null)
        val whole = maxOf(maxTokens, used).toFloat()
        return Bar(parts.map { it.first to it.second / whole }, ((whole - used) / whole).coerceAtLeast(0f), (maxTokens - used).coerceAtLeast(0))
    }
    fun kindLabel(k: String) = when (k) { "system" -> "System"; "tools" -> "Tools"; "summary" -> "Summary"; "messages" -> "Messages"; "toolResults" -> "Tool results"; "images" -> "Images"; else -> k.replaceFirstChar { it.uppercase() } }
    fun agoLine(ms: Long): String { val m = (ms / 60000).coerceAtLeast(0); return when { m < 1 -> "just now"; m < 60 -> "$m min ago"; m < 1440 -> "${m / 60} h ago"; else -> "${m / 1440} d ago" } }

    const val MIC_OFF = "The microphone is off for Hearth"

    /** "1 message waiting for the next step": what was sent while the run was busy and has not been read yet. */
    fun queueLine(n: Int): String = if (n == 1) "1 message waiting for the next step" else "$n messages waiting for the next step"

    /** What a dictation without its text says. [why]: known until the app is closed. */
    fun recordingLine(w: dev.dickey.hearth.voice.WaitingRecordings?): String? = w?.let { (it.why?.trimEnd('.')?.plus(". ") ?: "") + if (it.count == 1) "Your recording is kept." else "${it.count} recordings are kept." }

    /** The one line above the field. One thing at a time: a notice you just caused, else offline, else a run in progress. */
    fun composerLine(connection: String?, running: Boolean, runSeconds: Long, notice: String?, compacting: Boolean = false, quiet: String? = null, status: String? = null, recording: String? = null): ComposerLine? = when {
        notice == MIC_OFF -> ComposerLine(LineKind.Mic, MIC_OFF, "Open settings")
        notice != null -> ComposerLine(LineKind.Error, notice, null)
        recording != null -> ComposerLine(LineKind.Recording, recording, "Try again")
        quiet != null -> ComposerLine(LineKind.Quiet, quiet, null)
        connection != null -> ComposerLine(LineKind.Offline, connection, null)
        compacting -> ComposerLine(LineKind.Run, "Compacting · " + (if (runSeconds < 60) "$runSeconds s" else "${runSeconds / 60} min"), "Stop")
        running -> ComposerLine(LineKind.Run, "Working · " + (if (runSeconds < 60) "$runSeconds s" else "${runSeconds / 60} min") + (status?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""), "Stop")
        else -> null
    }
}

/** [Quiet] (1.15): a command did what was asked; grey, no dot. */
enum class LineKind { Run, Offline, Error, Mic, Quiet, /** A dictation that has no text yet. */ Recording }
data class ComposerLine(val kind: LineKind, val text: String, val action: String?)

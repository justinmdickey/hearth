package dev.dickey.hearth.feature.chat

import dev.dickey.hearth.model.ApprovalCard

/** What the transcript list draws, in order. */
sealed interface Row {
    val key: String
    data class Message(val item: ChatItem) : Row { override val key get() = item.key }
    /**
     * A run of work: steps (thinking and tool calls) plus any intermediate assistant messages between them,
     * collapsed to one "Working" row until opened. The opening ack (text before the first step) and the final
     * reply (text after the last step) stay as plain messages outside the group.
     */
    data class Working(override val key: String, val items: List<ChatItem>, val expanded: Boolean = false) : Row {
        val steps: List<StepItem> get() = items.filterIsInstance<StepItem>()
    }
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
    data class Queued(val index: Int, val text: String) : Row { override val key get() = "queued:$index" }
}

object ChatLogic {

    fun rows(t: Transcript, awayKey: String?, expanded: Set<String> = emptySet(), history: List<Transcript> = emptyList(), approvals: List<ApprovalCard> = emptyList(), freshAt: Long? = null, liveMarks: List<LiveMark> = emptyList(), titles: List<String> = emptyList(), more: Boolean = false): List<Row> =
        (if (more) listOf(Row.MoreEarlier()) else emptyList()) +
        history.flatMapIndexed { n, h ->
            if (titles.size != history.size) segment(h, null, expanded, "fresh:h$n", queue = false)
            else { val open = "earlier:$n" in expanded; listOf<Row>(Row.Earlier(titles[n], open, "earlier:$n")) + (if (open) segment(h, null, expanded, "fresh:h$n", queue = false) else emptyList()) }
        } + segment(t, awayKey, expanded, "fresh", queue = true, approvals = approvals, marks = liveMarks) +
            // Right after /new the new conversation has nothing yet, but the line must be there: it is how /new is seen.
            (if (history.isNotEmpty() && t.items.isEmpty()) listOf(Row.Fresh(freshAt, "fresh")) else emptyList()) +
            approvals.filter { a -> a.after == null || t.items.none { it.key == a.after } }.map { Row.Approval(it) }

    private fun segment(t: Transcript, awayKey: String?, expanded: Set<String>, freshKey: String, queue: Boolean, approvals: List<ApprovalCard> = emptyList(), marks: List<LiveMark> = emptyList()): List<Row> {
        val out = ArrayList<Row>()
        fun cards(vararg keys: String) { approvals.filter { it.after != null && it.after in keys }.forEach { out += Row.Approval(it) } }
        var i = 0
        val items = t.items
        if (items.isNotEmpty()) out += Row.Fresh(items.firstNotNullOfOrNull { it.key.substringAfter(":", "").substringBefore(":").toLongOrNull() }, freshKey)
        while (i < items.size) {
            val it = items[i]
            marks.firstOrNull { m -> m.index == i }?.let { m -> out += Row.Live(m.minutes, "live:${m.index}") }
            if (it.key == awayKey) out += Row.Away()
            if (it is StepItem) {
                // A run of work: steps, plus intermediate assistant messages that are followed by more steps.
                // An assistant message with no step after it (before the next user message) is the final reply: it stays outside.
                fun hasStepAfter(idx: Int): Boolean {
                    var k = idx + 1
                    while (k < items.size && items[k] !is UserItem && items[k] !is CompactItem) {
                        if (items[k] is StepItem) return true
                        k++
                    }
                    return false
                }
                var j = i
                while (j < items.size) {
                    val next = items[j]
                    if (next is StepItem && (j == i || next.key != awayKey)) j++
                    else if (next is AssistantItem && j > i && next.error == null && next.key != awayKey && hasStepAfter(j)) j++
                    else break
                }
                val run = items.subList(i, j)
                val groupKey = "working:${run.first().key}"
                // Expanded is one card row: the card renders the header and the steps inside it, so it can be tapped to collapse again.
                if (groupKey in expanded) out += Row.Working(groupKey, run, expanded = true)
                else {
                    out += Row.Working(groupKey, run)
                    cards(*run.map { it.key }.toTypedArray())
                }
                i = j
                continue
            }
            out += Row.Message(it)
            cards(it.key)
            i++
        }
        if (queue) t.queued.forEachIndexed { n, q -> out += Row.Queued(n, q) }
        return out
    }

    /** The card's kicker: ambiguous on purpose, no tool names. "Work" while live, "Work done" after. */
    fun workingLabel(steps: List<StepItem>): String = when {
        steps.any { it.status == StepStatus.Running } -> "Work"
        steps.any { it.status == StepStatus.Failed } -> "Work done · ${steps.count { it.status == StepStatus.Failed }} failed"
        else -> "Work done"
    }

    /** "4 steps · 42s" when a duration is known, else just the step count. */
    fun workingMeta(steps: List<StepItem>, now: Long = System.currentTimeMillis()): String {
        val start = steps.firstNotNullOfOrNull { it.startedAt } ?: return "${steps.size} steps"
        val end = steps.lastOrNull { it.endedAt != null }?.endedAt ?: now
        val sec = ((end - start) / 1000).coerceAtLeast(0)
        val dur = if (sec < 60) "${sec}s" else "${sec / 60}:${"%02d".format(sec % 60)}"
        return "${steps.size} steps · $dur"
    }

    /** "42 tok/s · 1,240 tokens · 29s" for the line under the last reply. */
    fun lastRunLine(run: LastRun): String = "${run.tokPerSec} tok/s · ${"%,d".format(run.tokens)} tokens · ${run.seconds}s"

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

    /** The one line above the field. One thing at a time: a notice you just caused, else offline, else a run in progress. */
    fun composerLine(connection: String?, running: Boolean, runSeconds: Long, notice: String?, compacting: Boolean = false, quiet: String? = null): ComposerLine? = when {
        notice == MIC_OFF -> ComposerLine(LineKind.Mic, MIC_OFF, "Open settings")
        notice != null -> ComposerLine(LineKind.Error, notice, null)
        quiet != null -> ComposerLine(LineKind.Quiet, quiet, null)
        connection != null -> ComposerLine(LineKind.Offline, connection, null)
        compacting -> ComposerLine(LineKind.Run, "Compacting · " + (if (runSeconds < 60) "$runSeconds s" else "${runSeconds / 60} min"), "Stop")
        running -> ComposerLine(LineKind.Run, "Working · " + (if (runSeconds < 60) "$runSeconds s" else "${runSeconds / 60} min"), "Stop")
        else -> null
    }
}

/** [Quiet] (1.15): a command did what was asked; grey, no dot. */
enum class LineKind { Run, Offline, Error, Mic, Quiet }
data class ComposerLine(val kind: LineKind, val text: String, val action: String?)

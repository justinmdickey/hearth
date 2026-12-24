package dev.dickey.hearth.feature.inbox

import dev.dickey.hearth.data.ChatKind
import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.data.InboxApproval
import dev.dickey.hearth.data.InboxCounts
import dev.dickey.hearth.data.InboxItem
import dev.dickey.hearth.data.InboxMark
import dev.dickey.hearth.data.InboxState
import dev.dickey.hearth.feature.chat.ApprovalText
import dev.dickey.hearth.feature.profiles.ConnectorLogic
import dev.dickey.hearth.feature.shell.whenLabel
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

enum class InboxSection(val label: String) { Needs("Needs you"), Working("Working"), Done("Done"), Snoozed("Snoozed") }

/** [NotSent] = a message of the person's waits in the chat, on this phone only. [Unknown] = the server says the chat needs the person for a reason this app does not know: the title and Open, nothing else. */
enum class RowKind { Approval, NotSent, Question, Reminder, Failed, Unknown, Working, Done, Snoozed }

/** What a swipe does. There is no swipe that answers an approval. */
enum class Swipe(val label: String) { Settle("Settle"), Snooze("Snooze"), Wake("Wake") }

/** What an approval row offers: [Whole] = the app has the whole text, Allow and Deny; [Part] = Open and Deny, never Allow. */
enum class Offer { Whole, Part }

/** One row as it is drawn. [time] is the little time at the right ("2:05 PM", with "1 of 2" for one of several approvals). */
data class InboxRow(
    val key: String, val kind: RowKind, val section: InboxSection, val item: InboxItem,
    val title: String, val second: String, val time: String,
    /** The approval ran out or was answered elsewhere: no buttons, until the next list. */
    val expired: Boolean = false,
) {
    val swipeRight: Swipe? get() = when (kind) { RowKind.Failed, RowKind.Reminder, RowKind.Done, RowKind.Snoozed -> Swipe.Settle; else -> null }
    val swipeLeft: Swipe? get() = when (kind) { RowKind.Failed, RowKind.Done, RowKind.Working, RowKind.Question, RowKind.Reminder -> Swipe.Snooze; RowKind.Snoozed -> Swipe.Wake; else -> null }
    /** Unread things are drawn heavier; work in progress and snoozed chats are quiet. */
    val strong: Boolean get() = section == InboxSection.Needs || section == InboxSection.Done
}

sealed interface InboxEntry {
    val key: String
    data class Header(val section: InboxSection, val count: Int) : InboxEntry { override val key get() = "section-" + section.name; val text get() = "${section.label} · $count" }
    data class Line(val row: InboxRow) : InboxEntry { override val key get() = row.key }
    /** There are finished chats beyond the ones listed: opens the chat list. */
    data object More : InboxEntry { override val key get() = "more" }
}

data class SnoozeChoice(val label: String, val at: String, val until: Long)

/** Everything the Inbox decides, without a screen. */
object InboxLogic {
    /** An approval row shows this many lines of its text and says how many more there are. */
    const val WHOLE_LINES = 6
    /** What a row that can only be opened or denied shows of it. */
    const val PART_LINES = 2
    /** As many as the card in the chat shows: a request that may be always allowed names its connector and tool first. */
    const val ALWAYS_LINES = 12
    /** The key of a row this phone adds starts with this; the server's are chat and approval ids. */
    private const val NOT_SENT = "not-sent:"
    const val PART_HINT = "Open to read all of it"
    /** A snooze choice closer than this is left out (the server refuses less than a minute ahead). */
    private const val SOON_MS = 5 * 60_000L

    fun section(item: InboxItem): InboxSection? = if (item.approval != null) InboxSection.Needs else when (item.chat.inbox?.state) {
        InboxMark.NEEDS -> InboxSection.Needs; InboxMark.WORKING -> InboxSection.Working; InboxMark.UNSEEN -> InboxSection.Done; InboxMark.SNOOZED -> InboxSection.Snoozed
        else -> null
    }

    fun kind(item: InboxItem): RowKind? = when (section(item)) {
        null -> null
        InboxSection.Needs -> if (item.approval != null) RowKind.Approval else if (item.question != null) RowKind.Question else if (item.chat.inbox?.reason == "reminder" && item.chat.reminder != null) RowKind.Reminder else if (item.chat.inbox?.reason == "failed") RowKind.Failed else RowKind.Unknown
        InboxSection.Working -> RowKind.Working
        InboxSection.Done -> RowKind.Done
        InboxSection.Snoozed -> RowKind.Snoozed
    }

    /**
     * The chats of the shown profile that hold a message this phone could not send ([ids]). One the phone's lists do not have in
     * this profile is left out. The server knows nothing of them and does not count them.
     */
    fun notSent(ids: Set<String>, chats: List<ChatSummary>, state: InboxState): List<ChatSummary> =
        if (!state.available || state.profile == null) emptyList()
        else (chats + state.list?.items.orEmpty().map { it.chat }).filter { it.id in ids && it.profileId == state.profile && it.deletedAt == null }.distinctBy { it.id }

    /**
     * The rows of [profile] in the order drawn: the four sections, each in the order the server gave. An item of another
     * profile, or in a state this app does not know, is not drawn. [expired] are item ids that answered "not found".
     * [notSent] are this phone's own rows: before everything that needs the person but approvals. [skew] is how far the server's
     * clock is ahead of [now]: an approval runs out by the server's.
     */
    fun rows(items: List<InboxItem>, profile: String?, expired: Set<String>, notSent: List<ChatSummary>, now: Long, zone: ZoneId = ZoneId.systemDefault(), skew: Long = 0L): List<InboxRow> {
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val seen = HashSet<String>()
        val all = items.mapNotNull { item ->
            if (profile == null || item.chat.profileId != profile) return@mapNotNull null
            val kind = kind(item) ?: return@mapNotNull null
            if (!seen.add(item.id)) return@mapNotNull null
            val mark = item.chat.inbox
            val a = item.approval
            val title = item.project?.let { "$it · ${item.chat.title}" } ?: item.chat.title
            val second = when (kind) {
                RowKind.Approval -> approvalLine(a!!)
                RowKind.NotSent -> "Not sent"
                RowKind.Question -> ApprovalText.visible(item.question!!.question)
                RowKind.Reminder -> reminderText(item.chat.reminder!!, now, zone)
                RowKind.Failed -> "Failed"
                RowKind.Unknown -> ""
                RowKind.Working -> workingFor(mark?.since, now)
                RowKind.Done -> ApprovalText.visible(item.chat.preview.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()).let { p -> if (item.chat.kind == ChatKind.Auto) listOf("Automation", p).filter { it.isNotEmpty() }.joinToString(" · ") else p }
                RowKind.Snoozed -> mark?.snoozedUntil?.let { "Until " + untilLabel(it, now, zone) } ?: "Snoozed"
            }
            val at = when (kind) { RowKind.Approval -> a!!.createdAt; RowKind.Question -> item.question!!.createdAt.takeIf { it > 0 } ?: mark?.since; RowKind.Working, RowKind.Snoozed -> null; else -> mark?.since }
            val time = listOfNotNull(if (kind == RowKind.Approval && item.count > 1) "${item.index} of ${item.count}" else null, at?.takeIf { it > 0 }?.let { whenLabel(it, today, zone) }).joinToString(" · ")
            InboxRow(item.id, kind, section(item)!!, item, title, second, time,
                expired = a != null && (item.id in expired || (a.expiresAt in 1..now + skew)))
        }
        val (needs, rest) = all.partition { it.section == InboxSection.Needs }
        val waiting = notSent.filter { profile != null && it.profileId == profile }.map { InboxRow(NOT_SENT + it.id, RowKind.NotSent, InboxSection.Needs, InboxItem(NOT_SENT + it.id, it), it.title, "Not sent", "") }
        val at = needs.indexOfFirst { it.kind != RowKind.Approval }.let { if (it < 0) needs.size else it }
        return needs.take(at) + waiting + needs.drop(at) + InboxSection.entries.flatMap { s -> rest.filter { it.section == s } }
    }

    /**
     * [state] with what this phone knows of its questions: one whose answer is on its way has its buttons grey, one that is
     * settled has no row any more, before the next list says so.
     */
    fun withQuestions(state: InboxState, q: dev.dickey.hearth.data.QuestionsState): InboxState {
        val mine = state.list?.items.orEmpty().filter { it.question != null && it.approval == null }
        val busy = mine.filter { it.question!!.id in q.answering }.map { it.id }
        val done = mine.filter { it.question!!.id in q.settled }.map { it.id }
        return if (busy.isEmpty() && done.isEmpty()) state else state.copy(answering = state.answering + busy, answered = state.answered + done)
    }

    /** Section labels with their counts, then the rows. A section with nothing is not drawn. Done says how many there are in all. */
    fun entries(rows: List<InboxRow>, counts: InboxCounts, more: Boolean): List<InboxEntry> {
        val out = ArrayList<InboxEntry>()
        for (s in InboxSection.entries) {
            val mine = rows.filter { it.section == s }
            if (mine.isEmpty()) continue
            out += InboxEntry.Header(s, if (s == InboxSection.Done && more) maxOf(mine.size, counts.unseen) else mine.size)
            mine.forEach { out += InboxEntry.Line(it) }
            if (s == InboxSection.Done && more) out += InboxEntry.More
        }
        return out
    }

    /** "Shell · delete 3 files": the tool in a word, then the server's own line about it. One line, nothing hidden in it. */
    fun approvalLine(a: InboxApproval): String =
        a.connector?.takeIf { it.whole }?.let { c -> listOf("Connector", ConnectorLogic.name(c.name), ConnectorLogic.words(c.tool)).joinToString(" · ") } ?: listOf(if (a.connector != null) "Connector" else toolLabel(a.tool), ApprovalText.visible(a.summary).replace('\n', ' ').trim()).filter { it.isNotEmpty() }.joinToString(" · ")

    fun toolLabel(tool: String?): String = when (val t = tool.orEmpty().trim()) {
        "" -> ""
        "bash", "shell" -> "Shell"
        else -> ApprovalText.visible(t).replace('_', ' ').replaceFirstChar { it.uppercase() }
    }

    /** The exact text as the row draws it: hidden and direction-changing characters written out. */
    fun shown(a: InboxApproval): String = ApprovalText.visible(a.detail)

    fun mayAlways(a: InboxApproval) = offer(a) == Offer.Whole && ApprovalText.mayAlways(a.connector, a.truncated)
    fun lines(a: InboxApproval) = if (offer(a) == Offer.Part) PART_LINES else if (mayAlways(a)) ALWAYS_LINES else WHOLE_LINES

    /**
     * What you approve is what runs: Allow only when the app has the whole text, however long it is. Text the server cut and an empty
     * text can only be opened or denied.
     */
    fun offer(a: InboxApproval): Offer = when {
        // The card says more about a connector than a row can: here Allow needs a text that itself names who asks, and nothing that deletes.
        a.connector != null && (!a.connector.whole || a.connector.destructive || !ConnectorLogic.namesItself(a.detail)) -> Offer.Part
        a.truncated || a.detail.isEmpty() -> Offer.Part
        (a.detailLength ?: 0) > a.detail.length -> Offer.Part
        else -> Offer.Whole
    }

    fun workingFor(since: Long?, now: Long): String {
        val min = if (since == null || since <= 0) 0 else ((now - since) / 60_000).coerceAtLeast(0)
        return when { min < 1 -> "Working"; min < 60 -> "Working · $min min"; else -> "Working · ${min / 60} h" }
    }

    /** "6 PM", "3:10 PM". */
    fun clock(z: ZonedDateTime): String {
        val h = z.hour
        return "${(h % 12).let { if (it == 0) 12 else it }}${if (z.minute == 0) "" else ":%02d".format(z.minute)} ${if (h < 12) "AM" else "PM"}"
    }

    /** When a snooze ends, as words after "until": "6 PM", "tomorrow, 9 AM", "Mon, 9 AM", "Jan 4, 9 AM". */
    fun untilLabel(until: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val z = Instant.ofEpochMilli(until).atZone(zone)
        val days = ChronoUnit.DAYS.between(Instant.ofEpochMilli(now).atZone(zone).toLocalDate(), z.toLocalDate())
        return when {
            days <= 0L -> clock(z)
            days == 1L -> "tomorrow, " + clock(z)
            days < 7L -> z.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.ENGLISH) + ", " + clock(z)
            else -> z.month.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.ENGLISH) + " " + z.dayOfMonth + ", " + clock(z)
        }
    }

    /** In 1 hour, Tonight (6 PM), Tomorrow (9 AM), Next week (Monday 9 AM). A choice already past, or the same moment as Tomorrow, is left out. */
    fun snoozeChoices(now: Long, zone: ZoneId = ZoneId.systemDefault()): List<SnoozeChoice> {
        val z = Instant.ofEpochMilli(now).atZone(zone)
        val day = z.toLocalDate()
        val hour = z.plusHours(1)
        val tonight = day.atTime(18, 0).atZone(zone)
        val tomorrow = day.plusDays(1).atTime(9, 0).atZone(zone)
        val monday = day.with(TemporalAdjusters.next(DayOfWeek.MONDAY)).atTime(9, 0).atZone(zone)
        fun ms(t: ZonedDateTime) = t.toInstant().toEpochMilli()
        val out = ArrayList<SnoozeChoice>()
        out += SnoozeChoice("In 1 hour", clock(hour), ms(hour))
        if (ms(tonight) - now >= SOON_MS) out += SnoozeChoice("Tonight", clock(tonight), ms(tonight))
        out += SnoozeChoice("Tomorrow", clock(tomorrow), ms(tomorrow))
        if (monday != tomorrow) out += SnoozeChoice("Next week", "Mon " + clock(monday), ms(monday))
        return out
    }

    /** The reminder's words, and first when it was due if it comes late. Hidden characters are written out. */
    fun reminderText(r: dev.dickey.hearth.data.Reminder, now: Long, zone: ZoneId = ZoneId.systemDefault()): String = listOfNotNull(if (r.late) "Was due " + dueLabel(r.due, now, zone) else null, ApprovalText.visible(r.text)).joinToString("\n")
    /** "9 AM", "yesterday, 9 AM", "Jan 4, 9 AM". */
    private fun dueLabel(due: Long, now: Long, zone: ZoneId): String {
        val z = Instant.ofEpochMilli(due).atZone(zone)
        return when (ChronoUnit.DAYS.between(z.toLocalDate(), Instant.ofEpochMilli(now).atZone(zone).toLocalDate())) {
            0L -> clock(z); 1L -> "yesterday, " + clock(z)
            else -> z.month.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.ENGLISH) + " " + z.dayOfMonth + ", " + clock(z)
        }
    }

    /** What the bar says after a settle or snooze. */
    fun heldLabel(until: Long?, now: Long, zone: ZoneId = ZoneId.systemDefault()): String = if (until == null) "Settled" else "Snoozed until " + untilLabel(until, now, zone)

    /** The drawer's number: nothing at zero. */
    fun badge(needsYou: Int): String? = if (needsYou > 0) needsYou.toString() else null

    /**
     * Where Back leads from a chat. A chat opened from the Inbox or from a notification goes back to the Inbox of its profile
     * (the profile was switched before the chat opened); on a server without the Inbox, Back does what it always did.
     */
    fun backToInbox(cameFromInbox: Boolean, inboxAvailable: Boolean): Boolean = cameFromInbox && inboxAvailable
}

/**
 * Rows do not move under the finger. While a finger is down the list drawn is the one from before the touch; what arrived
 * meanwhile is put in when the touch ends.
 */
class RowKeeper {
    private var shown: List<InboxEntry>? = null

    fun show(latest: List<InboxEntry>, touching: Boolean): List<InboxEntry> = shown?.takeIf { touching } ?: latest.also { shown = it }
}

/**
 * One thing on a row that can be tapped. A tap acts on what was under the finger when it went down, and only when exactly
 * that had been on screen, in that place, for [guardMs]. It does not matter why something moved, appeared or came out from
 * behind something: a new [place] or a new thing [shown] there starts the time again.
 */
class TapGuard<T : Any>(private val guardMs: Long = 400) {
    private var what: T? = null
    private var at: Any? = null
    private var since: Long? = null
    private var pressed = false
    private var held: T? = null

    /** [what] is drawn here now. */
    fun shown(what: T, now: Long) { if (what != this.what) { this.what = what; since = now } }
    /** Where it is now, and how much of it can be seen. Any value that is equal only for the same place. */
    fun place(at: Any, now: Long) { if (at != this.at) { this.at = at; since = now } }

    fun down(now: Long) { if (!pressed) { pressed = true; held = still(now) } }
    fun up() { pressed = false; held = null }
    /** What the tap may act on, or null. Without a finger (a screen reader, a keyboard) it is what is there now, under the same rule. */
    fun tapped(now: Long): T? = (if (pressed) held else still(now))?.takeIf { it == what }

    private fun still(now: Long): T? = what?.takeIf { _ -> at != null && since?.let { now - it >= guardMs } == true }
}

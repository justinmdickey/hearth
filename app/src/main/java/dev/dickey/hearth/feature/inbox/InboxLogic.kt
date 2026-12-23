package dev.dickey.hearth.feature.inbox

import dev.dickey.hearth.data.ChatKind
import dev.dickey.hearth.data.InboxApproval
import dev.dickey.hearth.data.InboxCounts
import dev.dickey.hearth.data.InboxItem
import dev.dickey.hearth.data.InboxMark
import dev.dickey.hearth.feature.chat.ApprovalText
import dev.dickey.hearth.feature.shell.whenLabel
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

enum class InboxSection(val label: String) { Needs("Needs you"), Working("Working"), Done("Done"), Snoozed("Snoozed") }

/** [Unknown] = the server says the chat needs the person for a reason this app does not know: the title and Open, nothing else. */
enum class RowKind { Approval, Failed, Unknown, Working, Done, Snoozed }

/** What a swipe does. There is no swipe that answers an approval. */
enum class Swipe(val label: String) { Settle("Settle"), Snooze("Snooze"), Wake("Wake") }

/** What an approval row offers: [Whole] = the whole text is on the row, Allow and Deny; [Part] = Open and Deny, never Allow. */
enum class Offer { Whole, Part }

/** One row as it is drawn. [time] is the little time at the right ("2:05 PM", with "1 of 2" for one of several approvals). */
data class InboxRow(
    val key: String, val kind: RowKind, val section: InboxSection, val item: InboxItem,
    val title: String, val second: String, val time: String,
    /** The approval ran out or was answered elsewhere: no buttons, until the next list. */
    val expired: Boolean = false,
    /** A message of the person's in this chat is shown as "Not sent" (the same mark the chat list carries). */
    val notSent: Boolean = false,
) {
    val swipeRight: Swipe? get() = when (kind) { RowKind.Failed, RowKind.Done, RowKind.Snoozed -> Swipe.Settle; else -> null }
    val swipeLeft: Swipe? get() = when (kind) { RowKind.Failed, RowKind.Done, RowKind.Working -> Swipe.Snooze; RowKind.Snoozed -> Swipe.Wake; else -> null }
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
    /** An approval row shows its whole text in at most this many lines, or it does not offer Allow. */
    const val WHOLE_LINES = 6
    /** What a row that cannot show it all shows of it. */
    const val PART_LINES = 2
    const val PART_HINT = "Open to read all of it"
    /** A snooze choice closer than this is left out (the server refuses less than a minute ahead). */
    private const val SOON_MS = 5 * 60_000L

    fun section(item: InboxItem): InboxSection? = if (item.approval != null) InboxSection.Needs else when (item.chat.inbox?.state) {
        InboxMark.NEEDS -> InboxSection.Needs; InboxMark.WORKING -> InboxSection.Working; InboxMark.UNSEEN -> InboxSection.Done; InboxMark.SNOOZED -> InboxSection.Snoozed
        else -> null
    }

    fun kind(item: InboxItem): RowKind? = when (section(item)) {
        null -> null
        InboxSection.Needs -> if (item.approval != null) RowKind.Approval else if (item.chat.inbox?.reason == "failed") RowKind.Failed else RowKind.Unknown
        InboxSection.Working -> RowKind.Working
        InboxSection.Done -> RowKind.Done
        InboxSection.Snoozed -> RowKind.Snoozed
    }

    /**
     * The rows of [profile] in the order drawn: the four sections, each in the order the server gave. An item of another
     * profile, or in a state this app does not know, is not drawn. [expired] are item ids that answered "not found".
     */
    fun rows(items: List<InboxItem>, profile: String?, expired: Set<String>, notSent: Set<String>, now: Long, zone: ZoneId = ZoneId.systemDefault()): List<InboxRow> {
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
                RowKind.Failed -> "Failed"
                RowKind.Unknown -> ""
                RowKind.Working -> workingFor(mark?.since, now)
                RowKind.Done -> ApprovalText.visible(item.chat.preview.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()).let { p -> if (item.chat.kind == ChatKind.Auto) listOf("Automation", p).filter { it.isNotEmpty() }.joinToString(" · ") else p }
                RowKind.Snoozed -> mark?.snoozedUntil?.let { "Until " + untilLabel(it, now, zone) } ?: "Snoozed"
            }
            val at = when (kind) { RowKind.Approval -> a!!.createdAt; RowKind.Working, RowKind.Snoozed -> null; else -> mark?.since }
            val time = listOfNotNull(if (kind == RowKind.Approval && item.count > 1) "${item.index} of ${item.count}" else null, at?.takeIf { it > 0 }?.let { whenLabel(it, today, zone) }).joinToString(" · ")
            InboxRow(item.id, kind, section(item)!!, item, title, second, time,
                expired = a != null && (item.id in expired || (a.expiresAt in 1..now)), notSent = item.chat.id in notSent)
        }
        return InboxSection.entries.flatMap { s -> all.filter { it.section == s } }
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
        listOf(toolLabel(a.tool), ApprovalText.visible(a.summary).replace('\n', ' ').trim()).filter { it.isNotEmpty() }.joinToString(" · ")

    fun toolLabel(tool: String?): String = when (val t = tool.orEmpty().trim()) {
        "" -> ""
        "bash", "shell" -> "Shell"
        else -> ApprovalText.visible(t).replace('_', ' ').replaceFirstChar { it.uppercase() }
    }

    /** The exact text as the row draws it: hidden and direction-changing characters written out. */
    fun shown(a: InboxApproval): String = ApprovalText.visible(a.detail)

    /**
     * What you approve is what runs: Allow only when the row shows the whole text. [lines] is how many lines the text takes at
     * the row's width and font size (null = not measured yet). Text the server cut, an empty text, and anything that needs more
     * than [WHOLE_LINES] lines can only be opened or denied.
     */
    fun offer(a: InboxApproval, lines: Int?): Offer = when {
        a.truncated || a.detail.isEmpty() -> Offer.Part
        (a.detailLength ?: 0) > a.detail.length -> Offer.Part
        shown(a).count { it == '\n' } + 1 > WHOLE_LINES -> Offer.Part
        lines == null || lines > WHOLE_LINES -> Offer.Part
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
 * meanwhile is put in when the touch ends. A row that has just moved (or just appeared) ignores taps on its buttons for
 * [guardMs], so a tap aimed at one row never lands on the row that slid into its place.
 */
class RowKeeper(private val guardMs: Long = 400) {
    private var shown: List<InboxEntry> = emptyList()
    private var places: Map<String, Int> = emptyMap()
    private val moved = HashMap<String, Long>()
    private var started = false

    fun show(latest: List<InboxEntry>, touching: Boolean, now: Long): List<InboxEntry> {
        if (touching && started) return shown
        // Where a row sits is decided by everything above it.
        val next = HashMap<String, Int>(latest.size * 2)
        var above = 17
        for (e in latest) { next[e.key] = above; above = above * 31 + e.key.hashCode() }
        for ((k, v) in next) if (places[k] != v) moved[k] = now
        moved.keys.retainAll(next.keys)
        places = next; shown = latest; started = true
        return shown
    }

    fun mayTap(key: String, now: Long): Boolean = moved[key]?.let { now - it >= guardMs } ?: true
}

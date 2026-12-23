package dev.dickey.hearth.inbox

import dev.dickey.hearth.feature.inbox.TapGuard
import dev.dickey.hearth.data.InboxState
import dev.dickey.hearth.data.InboxList
import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.data.InboxApproval
import dev.dickey.hearth.data.InboxCounts
import dev.dickey.hearth.data.InboxItem
import dev.dickey.hearth.data.InboxMark
import dev.dickey.hearth.feature.inbox.InboxEntry
import dev.dickey.hearth.feature.inbox.InboxLogic
import dev.dickey.hearth.feature.inbox.InboxSection
import dev.dickey.hearth.feature.inbox.Offer
import dev.dickey.hearth.feature.inbox.RowKeeper
import dev.dickey.hearth.feature.inbox.RowKind
import dev.dickey.hearth.feature.inbox.Swipe
import dev.dickey.hearth.net.InboxParse
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/** What the Inbox decides without a screen: sections, what an approval row may offer, rows that stay put, snooze times. Invented data. */
class InboxLogicTest {
    private val zone = ZoneId.of("America/Chicago")
    private fun at(y: Int, m: Int, d: Int, h: Int, min: Int = 0) = ZonedDateTime.of(y, m, d, h, min, 0, 0, zone).toInstant().toEpochMilli()
    private val now = at(2026, 12, 23, 14, 0)   // a Wednesday

    private fun chat(id: String, state: String?, reason: String? = null, profile: String = "personal", until: Long? = null, title: String = "Chat $id") =
        ChatSummary(id, title, profileId = profile, preview = "All done", inbox = InboxMark(state, reason, now - 600_000, until))
    private fun row(id: String, state: String?, reason: String? = null, profile: String = "personal", until: Long? = null) = InboxItem(id, chat(id, state, reason, profile, until))
    private fun approval(detail: String, truncated: Boolean = false, length: Int? = null) =
        InboxApproval("a1", "c1", "bash", "shell", "Run a command", detail, truncated, length ?: detail.length, now - 1000, now + 3_600_000)
    private fun approvalRow(id: String, chatId: String, detail: String = "ls", index: Int = 1, count: Int = 1) =
        InboxItem(id, chat(chatId, InboxMark.NEEDS, "approval"), approval = approval(detail).copy(id = id), index = index, count = count)
    private fun rows(items: List<InboxItem>, profile: String? = "personal", expired: Set<String> = emptySet()) = InboxLogic.rows(items, profile, expired, emptyList(), now, zone)

    @Test fun `rows come in four sections, each in the server's order`() {
        val r = rows(listOf(row("s1", InboxMark.SNOOZED, until = now + 3_600_000), row("d1", InboxMark.UNSEEN), row("w1", InboxMark.WORKING), row("f1", InboxMark.NEEDS, "failed"), approvalRow("a1", "c1"), row("d2", InboxMark.UNSEEN)))
        assertEquals(listOf("f1", "a1", "w1", "d1", "d2", "s1"), r.map { it.key })
        assertEquals(listOf(RowKind.Failed, RowKind.Approval, RowKind.Working, RowKind.Done, RowKind.Done, RowKind.Snoozed), r.map { it.kind })
        val e = InboxLogic.entries(r, InboxCounts(2, 1, 2, 1), more = false)
        assertEquals(listOf("Needs you · 2", "Working · 1", "Done · 2", "Snoozed · 1"), e.filterIsInstance<InboxEntry.Header>().map { it.text })
        assertEquals("section-Needs", e.first().key)
    }

    @Test fun `a section with nothing is not drawn, and Done says the full number when there is more`() {
        val e = InboxLogic.entries(rows(listOf(row("d1", InboxMark.UNSEEN))), InboxCounts(unseen = 73), more = true)
        assertEquals(listOf("Done · 73"), e.filterIsInstance<InboxEntry.Header>().map { it.text })
        assertTrue(e.last() is InboxEntry.More)
        assertTrue(InboxLogic.entries(emptyList(), InboxCounts(), false).isEmpty())
    }

    @Test fun `a row of another profile, or in a state this app does not know, is never drawn`() {
        val r = rows(listOf(row("p1", InboxMark.UNSEEN), row("w9", InboxMark.NEEDS, "failed", profile = "work"), row("x1", "paused"), row("n1", null)))
        assertEquals(listOf("p1"), r.map { it.key })
        assertTrue(rows(listOf(row("p1", InboxMark.UNSEEN)), profile = null).isEmpty())
    }

    @Test fun `a swipe never answers an approval, and an unknown reason offers no swipe either`() {
        val r = rows(listOf(approvalRow("a1", "c1"), row("q1", InboxMark.NEEDS, "question"), row("f1", InboxMark.NEEDS, "failed"), row("w1", InboxMark.WORKING), row("d1", InboxMark.UNSEEN), row("s1", InboxMark.SNOOZED, until = now + 60_000))).associateBy { it.key }
        assertNull(r["a1"]!!.swipeLeft); assertNull(r["a1"]!!.swipeRight)
        assertEquals(RowKind.Unknown, r["q1"]!!.kind); assertNull(r["q1"]!!.swipeLeft); assertNull(r["q1"]!!.swipeRight); assertEquals("", r["q1"]!!.second)
        assertEquals(Swipe.Settle, r["f1"]!!.swipeRight); assertEquals(Swipe.Snooze, r["f1"]!!.swipeLeft); assertEquals("Failed", r["f1"]!!.second)
        assertNull(r["w1"]!!.swipeRight); assertEquals(Swipe.Snooze, r["w1"]!!.swipeLeft)
        assertEquals(Swipe.Settle, r["d1"]!!.swipeRight); assertEquals(Swipe.Snooze, r["d1"]!!.swipeLeft)
        assertEquals(Swipe.Settle, r["s1"]!!.swipeRight); assertEquals(Swipe.Wake, r["s1"]!!.swipeLeft)
    }

    @Test fun `several approvals of one chat say which of how many`() {
        val r = rows(listOf(approvalRow("a1", "c1", index = 1, count = 2), approvalRow("a2", "c1", index = 2, count = 2), approvalRow("a3", "c2")))
        assertTrue(r[0].time.startsWith("1 of 2")); assertTrue(r[1].time.startsWith("2 of 2")); assertFalse(r[2].time.contains(" of "))
        assertEquals("Shell · Run a command", r[0].second)
    }

    @Test fun `Allow only beside a short whole command`() {
        assertEquals(Offer.Whole, InboxLogic.offer(approval("rm notes/old.txt"), lines = 1))
        assertEquals("not on screen together with its button", Offer.Part, InboxLogic.offer(approval("rm notes/old.txt"), lines = 1, fits = false))
        // Not measured yet: no Allow.
        assertEquals(Offer.Part, InboxLogic.offer(approval("rm notes/old.txt"), lines = null))
    }

    @Test fun `seven lines can only be opened or denied`() {
        val seven = (1..7).joinToString("\n") { "echo $it" }
        assertEquals(Offer.Part, InboxLogic.offer(approval(seven), lines = 7))
        assertEquals(Offer.Whole, InboxLogic.offer(approval((1..6).joinToString("\n") { "echo $it" }), lines = 6))
        // Six lines of text that wrap into more at this width.
        assertEquals(Offer.Part, InboxLogic.offer(approval((1..6).joinToString("\n") { "echo $it" }), lines = 9))
        // One long line that wraps into seven.
        assertEquals(Offer.Part, InboxLogic.offer(approval("x".repeat(400)), lines = 7))
    }

    @Test fun `a second command after a line break is on the row, or there is no Allow`() {
        val a = approval("ls\nrm -r notes")
        assertTrue(InboxLogic.shown(a).contains("rm -r notes"))
        assertEquals(Offer.Whole, InboxLogic.offer(a, lines = 2))
        // A carriage return cannot pass for nothing: it is written out, and what follows it is still there.
        val cr = approval("ls\rrm -r notes")
        assertFalse(InboxLogic.shown(cr).contains('\r')); assertTrue(InboxLogic.shown(cr).contains("rm -r notes"))
    }

    @Test fun `a right-to-left override is written out`() {
        val a = approval("echo \u202Etxt.sh")
        assertFalse(InboxLogic.shown(a).contains('\u202E'))
        assertTrue(InboxLogic.shown(a).contains("U+202E"))
        // The summary line too.
        assertFalse(InboxLogic.approvalLine(a.copy(summary = "Run \u202Ethis")).contains('\u202E'))
    }

    @Test fun `text the server cut is never beside Allow`() {
        assertEquals(Offer.Part, InboxLogic.offer(approval("ls", truncated = true), lines = 1))
        assertEquals(Offer.Part, InboxLogic.offer(approval("ls", length = 5000), lines = 1))
        assertEquals(Offer.Part, InboxLogic.offer(approval(""), lines = 0))
    }

    @Test fun `two thousand characters from a server that does not say whether it cut them count as cut`() {
        val a = InboxParse.approval(buildJsonObject { put("id", "a1"); put("sessionId", "c1"); put("tool", "bash"); put("summary", "Run"); put("detail", "x".repeat(2000)) })!!
        assertTrue(a.truncated)
        assertEquals(Offer.Part, InboxLogic.offer(a, lines = 1))
        val short = InboxParse.approval(buildJsonObject { put("id", "a1"); put("detail", "ls") })!!
        assertFalse(short.truncated)
    }

    @Test fun `an approval that ran out, or answered not found, shows as expired`() {
        val gone = rows(listOf(approvalRow("a1", "c1"), approvalRow("a2", "c2")), expired = setOf("a2"))
        assertEquals(listOf(false, true), gone.map { it.expired })
        val late = InboxLogic.rows(listOf(approvalRow("a1", "c1")), "personal", emptySet(), emptyList(), now + 4_000_000, zone)
        assertTrue(late.single().expired)
    }

    @Test fun `a phone whose clock is ahead does not call a fresh approval expired`() {
        val fast = now + 10 * 3_600_000L
        val items = listOf(approvalRow("a1", "c1"))
        assertTrue("by the phone's clock alone it would be", InboxLogic.rows(items, "personal", emptySet(), emptyList(), fast, zone).single().expired)
        assertFalse(InboxLogic.rows(items, "personal", emptySet(), emptyList(), fast, zone, skew = now - fast).single().expired)
        assertTrue("it still runs out", InboxLogic.rows(items, "personal", emptySet(), emptyList(), fast + 3_700_000, zone, skew = now - fast).single().expired)
    }

    @Test fun `a chat with a message that was not sent has a row before everything but approvals`() {
        val waiting = listOf(chat("s1", null, title = "Shed plans"), chat("s2", null, profile = "work"))
        val r = InboxLogic.rows(listOf(approvalRow("a1", "c1"), row("f1", InboxMark.NEEDS, "failed"), row("w1", InboxMark.WORKING)), "personal", emptySet(), waiting, now, zone)
        assertEquals(listOf(RowKind.Approval, RowKind.NotSent, RowKind.Failed, RowKind.Working), r.map { it.kind })
        val mine = r[1]
        assertEquals("Shed plans", mine.title); assertEquals("Not sent", mine.second); assertEquals("s1", mine.item.chat.id)
        assertEquals(InboxSection.Needs, mine.section)
        assertNull(mine.swipeLeft); assertNull(mine.swipeRight)
        assertEquals("Needs you · 3", (InboxLogic.entries(r, InboxCounts(needsYou = 2), false).first() as InboxEntry.Header).text)
        assertEquals("alone it is the whole Inbox", listOf(RowKind.NotSent), InboxLogic.rows(emptyList(), "personal", emptySet(), waiting, now, zone).map { it.kind })
    }

    @Test fun `only a chat this phone knows in this profile gets a Not sent row`() {
        val listed = listOf(chat("s1", null), chat("s2", null, profile = "work"), chat("s3", null))
        val st = InboxState(available = true, profile = "personal", list = InboxList(now, listOf(row("i1", InboxMark.UNSEEN), row("s1", InboxMark.UNSEEN)), InboxCounts()))
        assertEquals("once each; Work's and an unknown one are left out", listOf("s1", "i1"), InboxLogic.notSent(setOf("s1", "s2", "i1", "gone"), listed, st).map { it.id })
        assertTrue(InboxLogic.notSent(setOf("s1"), listed, InboxState(profile = "personal")).isEmpty())
    }

    private fun entries(vararg keys: String) = InboxLogic.entries(rows(keys.map { row(it, InboxMark.UNSEEN) }), InboxCounts(), false)

    @Test fun `rows do not move while a finger is down`() {
        val k = RowKeeper()
        val first = entries("a", "b", "c")
        assertEquals(first, k.show(first, touching = false))
        val next = entries("b", "c")
        assertEquals("the old list stays under the finger", first, k.show(next, touching = true))
        assertEquals(first, k.show(entries("c"), touching = true))
        assertEquals("the newest list when the finger lifts", entries("c"), k.show(entries("c"), touching = false))
    }

    private fun tap(g: TapGuard<String>, down: Long, up: Long = down, between: () -> Unit = {}): String? { g.down(down); between(); return g.tapped(up).also { g.up() } }

    @Test fun `a tap acts on what had been in its place for 400 ms`() {
        val g = TapGuard<String>()
        g.shown("rm a", 1000); g.place(10, 1000)
        assertNull(tap(g, 1399)); assertEquals("rm a", tap(g, 1400))
        g.shown("rm a", 2000); g.place(10, 2000)
        assertEquals("the same thing in the same place starts nothing", "rm a", tap(g, 2001))
        g.place(20, 3000)
        assertNull("it moved, for whatever reason", tap(g, 3399)); assertEquals("rm a", tap(g, 3400))
        g.shown("rm b", 4000)
        assertNull("another text in the same place", tap(g, 4399)); assertEquals("rm b", tap(g, 4400))
    }

    @Test fun `the finger's way down decides, not its way up`() {
        val g = TapGuard<String>()
        g.shown("rm a", 0); g.place(10, 0)
        assertNull("too early, however long it stays down", tap(g, down = 100, up = 5000))
        assertNull("the text changed under the finger", tap(g, down = 1000, up = 5000) { g.shown("rm b", 1100) })
        assertEquals("rm b", tap(g, down = 6000, up = 6100) { g.place(11, 6050) })
        // Without a finger (a screen reader): the same moment of stillness.
        g.shown("rm c", 7000)
        assertNull(g.tapped(7399)); assertEquals("rm c", g.tapped(7400))
    }

    @Test fun `snooze choices at ten past five`() {
        val c = InboxLogic.snoozeChoices(at(2026, 12, 23, 17, 10), zone)
        assertEquals(listOf("In 1 hour", "Tonight", "Tomorrow", "Next week"), c.map { it.label })
        assertEquals(listOf("6:10 PM", "6 PM", "9 AM", "Mon 9 AM"), c.map { it.at })
        assertEquals(listOf(at(2026, 12, 23, 18, 10), at(2026, 12, 23, 18, 0), at(2026, 12, 24, 9, 0), at(2026, 12, 28, 9, 0)), c.map { it.until })
    }

    @Test fun `at seven in the evening tonight is past and left out`() {
        val c = InboxLogic.snoozeChoices(at(2026, 12, 23, 19, 0), zone)
        assertEquals(listOf("In 1 hour", "Tomorrow", "Next week"), c.map { it.label })
        assertEquals("8 PM", c[0].at)
        // Two minutes before six is too close to be worth a row.
        assertFalse(InboxLogic.snoozeChoices(at(2026, 12, 23, 17, 58), zone).any { it.label == "Tonight" })
    }

    @Test fun `on a Sunday next week is tomorrow, so it is offered once`() {
        val c = InboxLogic.snoozeChoices(at(2026, 12, 27, 10, 0), zone)
        assertEquals(listOf("In 1 hour", "Tonight", "Tomorrow"), c.map { it.label })
        assertEquals(at(2026, 12, 28, 9, 0), c.last().until)
        // On a Monday, next week is the Monday after.
        assertEquals(at(2027, 1, 4, 9, 0), InboxLogic.snoozeChoices(at(2026, 12, 28, 10, 0), zone).last().until)
    }

    @Test fun `the bar says what was done, in 12-hour time`() {
        assertEquals("Settled", InboxLogic.heldLabel(null, now, zone))
        assertEquals("Snoozed until 6 PM", InboxLogic.heldLabel(at(2026, 12, 23, 18, 0), now, zone))
        assertEquals("Snoozed until tomorrow, 9 AM", InboxLogic.heldLabel(at(2026, 12, 24, 9, 0), now, zone))
        assertEquals("Snoozed until Mon, 9 AM", InboxLogic.heldLabel(at(2026, 12, 28, 9, 0), now, zone))
        assertEquals("Until 3:10 PM", rows(listOf(row("s1", InboxMark.SNOOZED, until = at(2026, 12, 23, 15, 10)))).single().second)
        assertEquals("12 AM", InboxLogic.untilLabel(at(2026, 12, 23, 0, 0), at(2026, 12, 23, 0, 0) - 1, zone).substringAfter(", "))
    }

    @Test fun `the drawer shows a number only when something needs you`() {
        assertNull(InboxLogic.badge(0)); assertEquals("3", InboxLogic.badge(3))
    }

    @Test fun `Back leads to the Inbox only for a chat opened from it, and never on an older server`() {
        assertTrue(InboxLogic.backToInbox(cameFromInbox = true, inboxAvailable = true))
        assertFalse(InboxLogic.backToInbox(cameFromInbox = false, inboxAvailable = true))
        assertFalse(InboxLogic.backToInbox(cameFromInbox = true, inboxAvailable = false))
    }

    @Test fun `working rows say for how long`() {
        assertEquals("Working", InboxLogic.workingFor(now - 20_000, now))
        assertEquals("Working · 4 min", InboxLogic.workingFor(now - 4 * 60_000, now))
        assertEquals("Working · 2 h", InboxLogic.workingFor(now - 125 * 60_000, now))
        assertEquals("Working", InboxLogic.workingFor(null, now))
    }
}

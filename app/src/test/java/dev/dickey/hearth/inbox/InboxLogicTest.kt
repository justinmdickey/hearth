package dev.dickey.hearth.inbox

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
    private fun rows(items: List<InboxItem>, profile: String? = "personal", expired: Set<String> = emptySet()) = InboxLogic.rows(items, profile, expired, emptySet(), now, zone)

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
        val late = InboxLogic.rows(listOf(approvalRow("a1", "c1")), "personal", emptySet(), emptySet(), now + 4_000_000, zone)
        assertTrue(late.single().expired)
    }

    @Test fun `a chat with a message that was not sent keeps its mark`() {
        val r = InboxLogic.rows(listOf(row("d1", InboxMark.UNSEEN), row("d2", InboxMark.UNSEEN)), "personal", emptySet(), setOf("d2"), now, zone)
        assertEquals(listOf(false, true), r.map { it.notSent })
    }

    private fun entries(vararg keys: String) = InboxLogic.entries(rows(keys.map { row(it, InboxMark.UNSEEN) }), InboxCounts(), false)

    @Test fun `rows do not move while a finger is down`() {
        val k = RowKeeper()
        val first = entries("a", "b", "c")
        assertEquals(first, k.show(first, touching = false, now = 0))
        val next = entries("b", "c")
        assertEquals("the old list stays under the finger", first, k.show(next, touching = true, now = 100))
        assertEquals(first, k.show(entries("c"), touching = true, now = 200))
        assertEquals("the newest list when the finger lifts", entries("c"), k.show(entries("c"), touching = false, now = 300))
    }

    @Test fun `a row that just moved ignores taps for 400 ms`() {
        val k = RowKeeper()
        k.show(entries("a", "b", "c"), false, 0)
        assertTrue("a first list is not a move the person saw", k.mayTap("b", 500))
        k.show(entries("b", "c"), false, 1000)   // a left: b and c moved up
        assertFalse(k.mayTap("b", 1000)); assertFalse(k.mayTap("c", 1399))
        assertTrue(k.mayTap("b", 1400)); assertTrue(k.mayTap("c", 1400))
        k.show(entries("b", "c", "d"), false, 2000)   // d is new at the end: b and c did not move
        assertTrue(k.mayTap("b", 2001)); assertFalse(k.mayTap("d", 2001)); assertTrue(k.mayTap("d", 2400))
        // The same list again moves nothing.
        k.show(entries("b", "c", "d"), false, 3000)
        assertTrue(k.mayTap("d", 3001))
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

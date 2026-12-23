package dev.dickey.hearth.projects

import dev.dickey.hearth.FakeProjects
import dev.dickey.hearth.feature.projects.ChangesLogic
import dev.dickey.hearth.feature.projects.ShipOffer
import dev.dickey.hearth.feature.projects.ChatAsk
import dev.dickey.hearth.feature.projects.DiffPiece
import dev.dickey.hearth.feature.projects.ProjectLogic
import dev.dickey.hearth.feature.projects.Tone
import dev.dickey.hearth.model.ChangeBase
import dev.dickey.hearth.model.ChangedFile
import dev.dickey.hearth.model.ProjectParse
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/** Projects, parts 4 and 6 without a screen: the line in the chat, what the project page offers, the diff's pieces, a ship run's sentences. */
class ChangesLogicTest {
    private val fake = FakeProjects()
    private val utc = ZoneId.of("UTC")
    private val today = LocalDate.of(2026, 12, 23)
    private fun p(o: JsonObject) = ProjectParse.project(o)!!
    private fun ready(checks: String = "passed", source: String = "command") = p(fake.project("p1", "Soda tracker", state = "ready_to_ship", files = 5, additions = 212, deletions = 40, checks = checks, checksSummary = "42 tests · 2 min", checksSource = source))
    private fun changes() = ProjectParse.changes(fake.changesOf("p1", fake.file("screens/Tracker.kt", 148, 31), fake.file("notes.txt", 3, 0, status = "untracked"), fake.file("logo.png", 0, 0, binary = true), fake.file("screens/History.kt", 22, 9), fake.file("old/Week.kt", 0, 39, status = "deleted")))
    private fun offer(project: dev.dickey.hearth.model.Project = ready(), checks: JsonObject? = null, noPlan: Boolean = false) = ChangesLogic.offer(project, changes(), checks?.let(ProjectParse::checks), noPlan)
    /** The line as one string. */
    private fun line(project: dev.dickey.hearth.model.Project, noPlan: Boolean = false) = ChangesLogic.chatLine(project, noPlan)?.let { listOfNotNull(it.text.ifEmpty { null }, it.bad).joinToString(" · ") }

    @Test fun `files are listed most changed first, with what is not text last`() {
        assertEquals(listOf("screens/Tracker.kt", "old/Week.kt", "screens/History.kt", "notes.txt", "logo.png"), ChangesLogic.order(changes().files).map { it.path })
        val f = changes().files
        assertEquals("New", ChangesLogic.tag(f[1])); assertEquals("Not text", ChangesLogic.tag(f[2])); assertEquals("Deleted", ChangesLogic.tag(f[4])); assertNull(ChangesLogic.tag(f[0]))
        assertEquals("top folder", ChangesLogic.folder("notes.txt")); assertEquals("screens/", ChangesLogic.folder("screens/Tracker.kt"))
        assertEquals("screens/ · was Week.kt", ChangesLogic.fileLine(ChangedFile("screens/WeekStrip.kt", "renamed", 0, 0, false, "old/Week.kt")))
        assertEquals("Soda tracker · 5 files · +212 \u221240", ChangesLogic.listSubtitle("Soda tracker", ready().changes!!))
        assertEquals("screens/ · +148 \u221231", ChangesLogic.fileSubtitle(f[0])); assertEquals("top folder · new file · 3 lines", ChangesLogic.fileSubtitle(f[1]))
        assertEquals("old/ · deleted · 39 lines", ChangesLogic.fileSubtitle(f[4])); assertEquals("top folder · changed", ChangesLogic.fileSubtitle(f[2]))
        assertEquals("History.kt, in screens, 22 lines added, 9 removed. Opens the changes.", ChangesLogic.spokenFile(f[3]))
    }

    @Test fun `what it was compared with is said in plain words, with a 12-hour time`() {
        val at = 1_798_003_600_000L
        assertEquals("Compared with the main copy · " + ProjectLogic.clock(at, utc), ChangesLogic.footer(ChangeBase("default-branch", "main", null), at, "github", utc))
        assertEquals("Compared with the copy on GitHub", ChangesLogic.footer(ChangeBase("upstream", null, null), null, "github", utc))
        assertEquals("Changes since the last save point", ChangesLogic.footer(ChangeBase("head", null, null), null, null, utc))
        assertNull(ChangesLogic.footer(ChangeBase("none", null, null), at, null, utc))
        assertTrue(ProjectLogic.clock(at, utc).endsWith("M"))
    }

    @Test fun `a diff becomes places, folded stretches and lines`() {
        val d = "diff --git a/a.kt b/a.kt\nindex 1..2 100644\n--- a/a.kt\n+++ b/a.kt\n@@ -10,4 +12,5 @@ fun x()\n keep\n-old\n+new\n+more\n keep2\n@@ -60 +58 @@\n-a\n+b\n\\ No newline at end of file\n"
        val p = ChangesLogic.pieces(d)
        assertEquals(DiffPiece.Gap(11), p[0]); assertEquals("11 lines not changed", (p[0] as DiffPiece.Gap).label)
        assertEquals(DiffPiece.Place("Lines 12 to 16"), p[1])
        assertEquals(listOf(DiffPiece.Line(' ', "keep"), DiffPiece.Line('-', "old"), DiffPiece.Line('+', "new"), DiffPiece.Line('+', "more"), DiffPiece.Line(' ', "keep2")), p.subList(2, 7))
        assertEquals(DiffPiece.Gap(41), p[7]); assertEquals(DiffPiece.Place("Line 58"), p[8])
        assertEquals(5, ChangesLogic.changedLines(p))
        assertEquals("Added: new", ChangesLogic.spokenLine(DiffPiece.Line('+', "new"))); assertEquals("Removed: old", ChangesLogic.spokenLine(DiffPiece.Line('-', "old")))
        assertTrue(ChangesLogic.pieces("").isEmpty())
        // Text that is no diff at all is still shown, never dropped.
        assertEquals(listOf(DiffPiece.Line(' ', "hello")), ChangesLogic.pieces("hello"))
        assertEquals("1 line not changed", DiffPiece.Gap(1).label)
        assertEquals("Lines 1,200 to 1,204", (ChangesLogic.pieces("@@ -1,1 +1200,5 @@\n+a")[1] as DiffPiece.Place).label)
    }

    // ---- what the project page offers, first match wins

    @Test fun `passed checks offer Ship`() {
        val o = offer(checks = fake.checksOf("p1"))
        assertTrue(o.ship); assertFalse(o.fix); assertNull(o.note)
    }

    @Test fun `unknown is never shown as passed, whatever the reason`() {
        for (reason in listOf("not_run", "stale", "not_accepted", "something_new", null)) {
            val o = offer(ready("unknown"), fake.checksOf("p1", status = "unknown", reason = reason, summary = null))
            assertFalse("$reason", o.ship); assertTrue(o.note!!.contains("Ship appears when"))
        }
        // An unknown status word from a newer server is unknown too.
        assertFalse(offer(ready("splendid"), null).ship)
        // Only the summary is held (the full answer has not come): still not passed.
        assertFalse(offer(ready("unknown"), null).ship)
        assertEquals("nor does the line in the chat call it ready", "5 files changed", line(ready("unknown")))
        assertEquals("5 files changed", line(ready("splendid")))
    }

    @Test fun `stale checks remember that they passed before`() {
        assertEquals("They passed before the latest change. Ship appears when they pass again.", offer(ready("unknown"), fake.checksOf("p1", status = "unknown", stale = true, reason = "stale", last = "passed")).note)
        assertEquals("Ship appears when the checks pass.", offer(ready("unknown"), fake.checksOf("p1", status = "unknown", stale = true, reason = "stale")).note)
    }

    @Test fun `failed checks - Fix the checks, and no Ship`() {
        val names = listOf("Week starting Sunday counts 7 days", "Total survives a midnight entry", "Three", "Four", "Five")
        val checks = fake.checksOf("p1", status = "failed", summary = "5 of 44 tests failed", failures = names)
        val o = offer(ready("failed"), checks)
        assertTrue(o.fix); assertFalse(o.ship); assertEquals("Ship stays off until the checks pass.", o.note)
        assertEquals("The checks failed: ${names.joinToString("; ")}. Find the cause and fix it.", ChangesLogic.fixMessage(ProjectParse.checks(checks), null))
        assertEquals("The checks failed: The build broke. Find the cause and fix it.", ChangesLogic.fixMessage(null, "The build broke."))
        assertEquals("The checks failed. Find the cause and fix it.", ChangesLogic.fixMessage(null, null))
    }

    @Test fun `running checks, no checks, and checks the repo runs itself`() {
        val running = offer(ready("running"), fake.checksOf("p1", status = "running", summary = null))
        assertFalse(running.ship); assertEquals("Ship appears when the checks pass.", running.note)
        val none = offer(ready("unknown", "none"), fake.checksOf("p1", status = "unknown", source = "none", reason = "not_set_up", command = null, summary = "No checks are set up for this project."))
        assertTrue("no checks is a warning on the sheet, not a wall", none.ship)
        val ci = offer(ready("unknown", "ci"), fake.checksOf("p1", status = "unknown", source = "ci", reason = "ci_not_seen", command = null, summary = null))
        assertTrue(ci.ship); assertTrue(ci.note!!.contains("have not seen these files yet"))
    }

    @Test fun `nothing is offered while a run is live, with no changes, or in an archived project`() {
        assertEquals(ShipOffer(), offer(p(fake.project("p1", "Soda tracker", state = "working", files = 5, checks = "passed")), fake.checksOf("p1")))
        assertEquals(ShipOffer(), ChangesLogic.offer(p(fake.project("p1", "Soda tracker", files = 0, checks = "passed", shipped = "1.3.2")), null, null))
        assertEquals(ShipOffer(), ChangesLogic.offer(p(fake.project("p1", "Soda tracker", files = null, checks = "passed")), null, null))
        assertEquals(ShipOffer(), offer(p(fake.project("p1", "x", state = "cloning", clonePercent = 3))))
        assertEquals(ShipOffer(), offer(p(fake.project("p1", "x", archived = true, files = 5, checks = "passed"))))
    }

    @Test fun `a folder without history says so, and is not shipped`() {
        val o = ChangesLogic.offer(ready(), ProjectParse.changes(fake.changesOf("p1", isRepo = false)), null)
        assertFalse(o.ship); assertTrue(o.note!!.contains("keeps no history"))
    }

    @Test fun `after the server said it has no way to ship, Ship becomes Set up shipping`() {
        val o = offer(checks = fake.checksOf("p1"), noPlan = true)
        assertFalse(o.ship); assertTrue(o.setUpShipping)
        assertEquals("and the line does not say ready", "5 files changed", line(ready(), noPlan = true))
    }

    @Test fun `Fix the checks goes to the chat the person came from, if it is the project's`() {
        val chats = listOf("c3", "c2", "c1").map { dev.dickey.hearth.data.ChatSummary(it, it) }
        val project = p(fake.project("p1", "Soda tracker", files = 5, lastChatId = "c2"))
        assertEquals("c1", ChangesLogic.fixChat(chats, project, "c1")!!.id)
        assertEquals("a chat of something else is on screen: the project's last one", "c2", ChangesLogic.fixChat(chats, project, "other")!!.id)
        assertEquals("the last one is gone: the newest there is", "c3", ChangesLogic.fixChat(chats, p(fake.project("p1", "Soda tracker", lastChatId = "gone")), null)!!.id)
        assertNull(ChangesLogic.fixChat(emptyList(), project, "c1"))
        val ask = ChatAsk("c1", "Fix it", 1_000)
        assertTrue(ask.isFor("c1", 1_200)); assertFalse("no other chat takes it", ask.isFor("c2", 1_200)); assertFalse("nor this one, much later", ask.isFor("c1", 60_000))
    }

    @Test fun `the test build row appears only for something real`() {
        fun tb(status: String, url: String? = null, message: String? = null) = ChangesLogic.testBuild(ProjectParse.checks(fake.checksOf("p1", testBuild = kotlinx.serialization.json.buildJsonObject {
            put("status", kotlinx.serialization.json.JsonPrimitive(status)); put("version", kotlinx.serialization.json.JsonPrimitive("1.4.0-test"))
            url?.let { put("installUrl", kotlinx.serialization.json.JsonPrimitive(it)) }; message?.let { put("message", kotlinx.serialization.json.JsonPrimitive(it)) }
        })).testBuild)
        assertNull(ChangesLogic.testBuild(ProjectParse.checks(fake.checksOf("p1")).testBuild))
        assertEquals("Test build 1.4.0-test", tb("ready", "https://example.com/a.apk")!!.text)
        assertEquals("https://example.com/a.apk", tb("ready", "https://example.com/a.apk")!!.installUrl)
        assertEquals("Building a test build\u2026", tb("building")!!.text)
        assertEquals("The signing step failed.", tb("failed", message = "The signing step failed.")!!.text)
        assertNull(tb("something_new"))
    }

    // ---- the line above the message box

    @Test fun `the line says how many files changed, and what the checks say`() {
        assertEquals("5 files changed · Ready to ship", line(ready()))
        assertEquals("5 files changed · Checks running", line(ready("running")))
        assertEquals("5 files changed · Checks failed", line(ready("failed"))); assertEquals("only that part is in the error colour", "Checks failed", ChangesLogic.chatLine(ready("failed"))!!.bad)
        assertNull(ChangesLogic.chatLine(ready())!!.bad)
        assertEquals("1 file changed", line(p(fake.project("p1", "S", files = 1))))
        assertEquals("not while somebody works in it", "5 files changed", line(p(fake.project("p1", "S", state = "working", files = 5, checks = "passed"))))
        assertNull(line(p(fake.project("p1", "S", files = 0, checks = "passed", shipped = "1.3.2")))); assertNull(line(p(fake.project("p1", "S", files = null))))
        assertNull(line(p(fake.project("p1", "S", archived = true, files = 5, checks = "passed")))); assertNull(line(p(fake.project("p1", "S", state = "cloning", clonePercent = 3))))
    }

    @Test fun `a plain folder with nothing to ship has no line and is ready nowhere`() {
        fun plain(source: String = "none", repo: String? = null, shipped: String? = null, ship: JsonObject? = null) = p(fake.project("p1", "Recipes", state = "ready_to_ship", files = 3, checksSource = source, repo = repo, shipped = shipped, ship = ship, lastWorkedAt = 1_798_003_600_000))
        val none = plain()
        assertNull(line(none))
        assertTrue(ProjectLogic.stateLine(none, today = today, zone = utc).text.startsWith("Last worked"))
        assertNull(dev.dickey.hearth.widget.WidgetWorkLogic.of(listOf(none)))
        assertEquals("Recipes is done" to "3 files changed.", dev.dickey.hearth.notify.NotifyLogic.doneNote(none, "Done."))
        assertTrue("its own page still offers Ship", ChangesLogic.offer(none, null, null).ship)
        // Each of the three alone brings it back.
        for (one in listOf(plain(source = "command"), plain(repo = "sam/recipes"), plain(shipped = "1.0.0"))) {
            assertTrue(line(one)!!.startsWith("3 files changed"))
            assertEquals("Ready to ship", ProjectLogic.stateLine(one, today = today, zone = utc).text)
            assertEquals("ready", dev.dickey.hearth.widget.WidgetWorkLogic.of(listOf(one))!!.kind)
        }
        // So does a ship run.
        assertFalse(ProjectLogic.nothingToShip(plain(ship = fake.shipRun("s1", "1.0.0", "running", "Name it" to "running"))))
    }

    @Test fun `after a ship the line says how it ended, until the project moves on`() {
        fun after(status: String, state: String, detail: String?, files: Int, worked: Long? = null) =
            p(fake.project("p1", "S", state = state, detail = detail, files = files, checks = "passed", lastWorkedAt = worked, ship = fake.shipRun("s1", "1.2.0", status, "Name it" to "done", finishedAt = 1_798_003_900_000)))
        assertEquals("Shipped 1.2.0", line(after("done", "idle", null, 0, worked = 1_798_003_600_000)))
        assertNull("somebody worked in it since", line(after("done", "idle", null, 0, worked = 1_798_004_900_000)))
        assertEquals("new changes", "2 files changed · Ready to ship", line(after("done", "ready_to_ship", null, 2)))
        assertEquals("Shipping failed", line(after("failed", "needs_you", "ship_failed", 5))); assertEquals("Shipping failed", ChangesLogic.chatLine(after("failed", "needs_you", "ship_failed", 5))!!.bad)
        assertEquals("Shipping failed", line(after("interrupted", "needs_you", "ship_interrupted", 5)))
        assertEquals("Shipping stopped", line(after("stopped", "needs_you", "ship_stopped", 5))); assertNull(ChangesLogic.chatLine(after("stopped", "needs_you", "ship_stopped", 5))!!.bad)
        assertEquals("5 files changed · Ready to ship", line(after("failed", "ready_to_ship", null, 5)))
        assertNull("the shipping line has the place", line(after("running", "working", null, 5)))
    }

    // ---- ship

    private fun run(status: String, vararg steps: Pair<String, String>, stop: Boolean = false, message: String? = null) = ProjectParse.ship(fake.shipRun("s1", "1.4.0", status, *steps, message = message, stopRequested = stop, finishedAt = if (status == "running") null else 1_798_003_900_000))!!

    @Test fun `a running ship takes the place of the offer, and so does one that did not finish`() {
        val live = p(fake.project("p1", "Soda tracker", state = "working", files = 5, checks = "passed", ship = fake.shipRun("s1", "1.4.0", "running", "Merge" to "done", "Name it" to "running")))
        assertEquals("running", ChangesLogic.offer(live, null, null).run!!.status); assertFalse(ChangesLogic.offer(live, null, null).ship)
        val failed = p(fake.project("p1", "Soda tracker", state = "needs_you", detail = "ship_failed", files = 5, checks = "passed", ship = fake.shipRun("s1", "1.4.0", "failed", "Merge" to "done", "Publish" to "failed")))
        assertEquals("failed", ChangesLogic.offer(failed, null, null).run!!.status); assertFalse(ChangesLogic.offer(failed, null, null).ship)
        // Once the server has moved the project on (files changed, or shipped), the ordinary offer is back.
        val moved = p(fake.project("p1", "Soda tracker", state = "ready_to_ship", files = 5, checks = "passed", ship = fake.shipRun("s1", "1.4.0", "failed", "Merge" to "done", "Publish" to "failed")))
        assertNull(ChangesLogic.offer(moved, null, null).run); assertTrue(ChangesLogic.offer(moved, null, null).ship)
    }

    @Test fun `the ship card says exactly what is done and what is not`() {
        val now = 1_798_003_800_000L + 125_000
        val live = ChangesLogic.shipCard(run("running", "Merge" to "done", "Name it" to "running", "Publish" to "pending"), now, utc)
        assertEquals("Shipping", live.caption); assertEquals("1.4.0", live.right); assertEquals(listOf("Done", "Running", ""), live.steps.map { it.second }); assertFalse(live.again)
        val stopping = ChangesLogic.shipCard(run("running", "Merge" to "done", "Name it" to "running", "Publish" to "pending", stop = true), now, utc)
        assertEquals("Stopping", stopping.caption); assertEquals("Won\u2019t start", stopping.steps[2].second)
        val stopped = ChangesLogic.shipCard(run("stopped", "Merge" to "done", "Name it" to "done", "Publish" to "skipped"), now, utc)
        assertEquals("Shipping stopped", stopped.caption); assertEquals("You stopped it after step 2. Steps 1 and 2 are done and were not undone.", stopped.neutral); assertEquals("Not started", stopped.steps[2].second); assertTrue(stopped.again)
        val failed = ChangesLogic.shipCard(run("failed", "Merge" to "done", "Name it" to "done", "Build the release" to "failed", "Publish" to "skipped"), now, utc)
        assertEquals("Shipping failed", failed.caption); assertEquals("Step 3 failed: Build the release.", failed.bad); assertEquals("error: could not publish", failed.excerpt)
        assertEquals("Steps 1 and 2 are done and were not undone. Nothing after step 3 ran.", failed.neutral); assertEquals(Tone.Bad, failed.tone); assertTrue(failed.again); assertEquals("error: could not publish", failed.output)
        val cut = ChangesLogic.shipCard(run("interrupted", "Merge" to "done", "Name it" to "failed", message = "The server restarted while shipping."), now, utc)
        assertEquals("Shipping interrupted", cut.caption); assertEquals("The server restarted while shipping.", cut.bad); assertEquals("Step 1 is done and was not undone. Look before shipping again.", cut.neutral)
        // A status this app has never heard of is shown as its own word, never as shipped.
        val odd = ChangesLogic.shipCard(run("paused", "Merge" to "done", "Publish" to "weird"), now, utc)
        assertEquals("Shipping: paused", odd.caption); assertEquals("Not started", odd.steps[1].second); assertFalse(odd.tone == Tone.Good)
        assertEquals("Nothing was done.", ChangesLogic.doneSentence(0)); assertEquals("Steps 1 to 4 are done and were not undone.", ChangesLogic.doneSentence(4))
    }

    @Test fun `the line above the message box offers Stop until it was asked for`() {
        val now = 1_798_003_800_000L + 125_000
        assertEquals("Shipping · 2 min" to true, ChangesLogic.shipLine(run("running", "Merge" to "done", "Name it" to "running"), now))
        assertEquals("Stopping when \u201cName it\u201d finishes" to false, ChangesLogic.shipLine(run("running", "Merge" to "done", "Name it" to "running", stop = true), now))
        assertNull(ChangesLogic.shipLine(run("failed", "Merge" to "failed"), now))
        assertEquals("1 hr 5 min", ChangesLogic.elapsed(65 * 60_000L)); assertEquals("under a minute", ChangesLogic.elapsed(20_000))
    }

    @Test fun `plan refusals and versions`() {
        assertEquals("Files changed after the plan was made, so nothing was shipped.", ChangesLogic.staleReason("tree_changed"))
        assertEquals("This plan was made more than 15 minutes ago, so nothing was shipped.", ChangesLogic.staleReason("plan_expired"))
        assertEquals("The checks no longer pass, so nothing was shipped.", ChangesLogic.staleReason("checks_failed"))
        assertNull(ChangesLogic.staleReason("busy"))
        assertTrue(ChangesLogic.versionOk("1.0.0")); assertTrue(ChangesLogic.versionOk(" 12.4.10 ")); assertFalse(ChangesLogic.versionOk("1.0")); assertFalse(ChangesLogic.versionOk("v1.0.0")); assertFalse(ChangesLogic.versionOk(""))
    }

    @Test fun `the chat header follows the ship`() {
        val shipping = p(fake.project("p1", "Soda tracker", state = "working", files = 5, ship = fake.shipRun("s1", "1.4.0", "running", "Merge" to "running")))
        assertEquals("One-page layout · shipping 1.4.0", ProjectLogic.subtitle(shipping, "One-page layout", false))
        assertEquals("One-page layout · shipping failed", ProjectLogic.subtitle(p(fake.project("p1", "S", state = "needs_you", detail = "ship_failed", files = 5)), "One-page layout", false))
        assertEquals("One-page layout · shipping stopped", ProjectLogic.subtitle(p(fake.project("p1", "S", state = "needs_you", detail = "ship_stopped", files = 5)), "One-page layout", false))
        assertEquals("the count is above the message box, not here too", "One-page layout", ProjectLogic.subtitle(ready(), "One-page layout", false))
    }
}

package dev.dickey.hearth.projects

import dev.dickey.hearth.FakeProjects
import dev.dickey.hearth.feature.projects.CardUi
import dev.dickey.hearth.feature.projects.ChangesLogic
import dev.dickey.hearth.feature.projects.CheckAction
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

/** Projects, parts 4 and 6 without a screen: the card's states, the diff's pieces, the ship card's sentences. */
class ChangesLogicTest {
    private val fake = FakeProjects()
    private val utc = ZoneId.of("UTC")
    private val today = LocalDate.of(2026, 12, 23)
    private fun p(o: JsonObject) = ProjectParse.project(o)!!
    private fun ready(checks: String = "passed", source: String = "command") = p(fake.project("p1", "Soda tracker", state = "ready_to_ship", files = 5, additions = 212, deletions = 40, checks = checks, checksSummary = "42 tests · 2 min", checksSource = source))
    private fun changes() = ProjectParse.changes(fake.changesOf("p1", fake.file("screens/Tracker.kt", 148, 31), fake.file("notes.txt", 3, 0, status = "untracked"), fake.file("logo.png", 0, 0, binary = true), fake.file("screens/History.kt", 22, 9), fake.file("old/Week.kt", 0, 39, status = "deleted")))
    private fun card(project: dev.dickey.hearth.model.Project = ready(), checks: JsonObject? = null, working: Boolean = false, saved: Long? = null, noPlan: Boolean = false) =
        ChangesLogic.card(project, changes(), checks?.let(ProjectParse::checks), working, saved, noPlan, today, utc)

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

    @Test fun `a long path loses its front, never the file name`() {
        assertEquals("a/b.kt", ChangesLogic.shortPath("a/b.kt"))
        val s = ChangesLogic.shortPath("app/src/main/java/dev/example/feature/settings/NotificationQuiet.kt")
        assertTrue(s, s.startsWith("\u2026/") && s.endsWith("/NotificationQuiet.kt") && s.length <= 36)
        assertEquals("\u2026/AVeryLongFileNameThatFillsTheWholeRowByItself.kt", ChangesLogic.shortPath("x/y/AVeryLongFileNameThatFillsTheWholeRowByItself.kt"))
    }

    // ---- the card, first match wins

    @Test fun `passed checks - files, the checks row and Ship`() {
        val c = card(checks = fake.checksOf("p1"))
        assertEquals(CardUi.Kind.Changes, c.kind); assertEquals("the full answer counts, not the summary", "5 files  +173 \u221279", c.header)
        assertEquals(listOf("screens/Tracker.kt", "old/Week.kt"), c.files.map { it.path }); assertEquals(3, c.more)
        assertEquals("Checks passed", c.check!!.text); assertEquals(Tone.Good, c.check!!.tone); assertEquals("42 tests · 2 min", c.checkDetail)
        assertTrue(c.ship); assertFalse(c.fix); assertNull(c.note)
        assertEquals("Changes: 5 files, 173 lines added, 79 removed", c.spoken)
    }

    @Test fun `unknown is never shown as passed, whatever the reason`() {
        for (reason in listOf("not_run", "stale", "not_accepted", "something_new", null)) {
            val c = card(ready("unknown"), fake.checksOf("p1", status = "unknown", reason = reason, summary = null))
            assertFalse("$reason", c.check!!.text.contains("passed", ignoreCase = true)); assertFalse("$reason", c.ship); assertTrue(c.note!!.contains("Ship appears when"))
        }
        // An unknown status word from a newer server is unknown too.
        val odd = card(ready("splendid"), null)
        assertFalse(odd.ship); assertEquals("Checks not run yet", odd.check!!.text)
        // Only the summary is held (the full answer has not come): still not passed.
        assertFalse(card(ready("unknown"), null).ship)
    }

    @Test fun `stale checks say so, and remember that they passed before`() {
        val c = card(ready("unknown"), fake.checksOf("p1", status = "unknown", stale = true, reason = "stale", last = "passed"))
        assertEquals("Not checked since the last change", c.check!!.text); assertEquals(CheckAction.Run, c.checkAction)
        assertEquals("They passed before the latest change. Ship appears when they pass again.", c.note)
        assertEquals("Ship appears when the checks pass.", card(ready("unknown"), fake.checksOf("p1", status = "unknown", stale = true, reason = "stale")).note)
    }

    @Test fun `a command nobody has accepted is waiting for an OK, with Review`() {
        val c = card(ready("unknown"), fake.checksOf("p1", status = "unknown", reason = "not_accepted", accepted = false))
        assertEquals("Checks are waiting for your OK", c.check!!.text); assertEquals(CheckAction.Review, c.checkAction); assertFalse(c.ship)
    }

    @Test fun `failed checks - names, Fix the checks, and no Ship`() {
        val names = listOf("Week starting Sunday counts 7 days", "Total survives a midnight entry", "Three", "Four", "Five")
        val checks = fake.checksOf("p1", status = "failed", summary = "5 of 44 tests failed", failures = names)
        val c = card(ready("failed"), checks)
        assertEquals("Checks failed", c.check!!.text); assertEquals("5 of 44 tests failed", c.checkDetail); assertEquals(names.take(3), c.failures); assertEquals(2, c.moreFailures)
        assertTrue(c.fix); assertFalse(c.ship); assertEquals("Ship stays off until the checks pass.", c.note)
        assertEquals("The checks failed: ${names.joinToString("; ")}. Find the cause and fix it.", ChangesLogic.fixMessage(ProjectParse.checks(checks), null))
        assertEquals("The checks failed: The build broke. Find the cause and fix it.", ChangesLogic.fixMessage(null, "The build broke."))
        assertEquals("The checks failed. Find the cause and fix it.", ChangesLogic.fixMessage(null, null))
        assertEquals("Checks failed, 5 of 44 tests failed", ChangesLogic.announce(c))
    }

    @Test fun `running checks, no checks, and checks the repo runs itself`() {
        val running = card(ready("running"), fake.checksOf("p1", status = "running", summary = null))
        assertEquals("Checks running", running.check!!.text); assertFalse(running.ship); assertEquals("Ship appears when the checks pass.", running.note)
        val none = card(ready("unknown", "none"), fake.checksOf("p1", status = "unknown", source = "none", reason = "not_set_up", command = null, summary = "No checks are set up for this project."))
        assertEquals("No checks set up", none.check!!.text); assertEquals("nothing is tested", none.checkDetail); assertTrue("no checks is a warning on the sheet, not a wall", none.ship)
        val ci = card(ready("unknown", "ci"), fake.checksOf("p1", status = "unknown", source = "ci", reason = "ci_not_seen", command = null, summary = null))
        assertEquals("Checked by the repo, after it is sent", ci.check!!.text); assertTrue(ci.ship); assertNull(ci.checkAction)
    }

    @Test fun `while a run is live the card only says so`() {
        val c = card(p(fake.project("p1", "Soda tracker", state = "working", files = 5)), fake.checksOf("p1"), working = true)
        assertEquals(CardUi.Kind.Working, c.kind); assertFalse(c.ship)
    }

    @Test fun `nothing changed - no card, or one grey line after a ship`() {
        fun none(shipped: String?) = ChangesLogic.card(p(fake.project("p1", "Soda tracker", files = 0, shipped = shipped)), null, null, false, today = today, zone = utc)
        assertEquals(CardUi.Kind.Hidden, none(null).kind)
        assertEquals(CardUi.Kind.Line, none("1.3.2").kind); assertTrue(none("1.3.2").line!!.startsWith("Nothing waiting to ship · last shipped 1.3.2 "))
        assertEquals(CardUi.Kind.Hidden, ChangesLogic.card(p(fake.project("p1", "Soda tracker", files = null)), null, null, false).kind)
        assertEquals(CardUi.Kind.Hidden, ChangesLogic.card(p(fake.project("p1", "x", state = "cloning", clonePercent = 3)), null, null, false).kind)
    }

    @Test fun `a folder without history says so instead of no changes`() {
        val c = ChangesLogic.card(ready(), ProjectParse.changes(fake.changesOf("p1", isRepo = false)), null, false)
        assertEquals(CardUi.Kind.NoRepo, c.kind); assertTrue(c.line!!.contains("keeps no history"))
    }

    @Test fun `offline the numbers stay, as a saved copy`() {
        val c = card(checks = fake.checksOf("p1"), saved = 1_798_003_600_000)
        assertEquals("Saved copy from " + ProjectLogic.clock(1_798_003_600_000, utc), c.saved); assertTrue(c.ship)
    }

    @Test fun `after the server said it has no way to ship, Ship becomes Set up shipping`() {
        val c = card(checks = fake.checksOf("p1"), noPlan = true)
        assertFalse(c.ship); assertTrue(c.setUpShipping)
    }

    @Test fun `the test build row appears only for something real`() {
        fun tb(status: String, url: String? = null, message: String? = null) = kotlinx.serialization.json.buildJsonObject { put("status", kotlinx.serialization.json.JsonPrimitive(status)); put("version", kotlinx.serialization.json.JsonPrimitive("1.4.0-test")); url?.let { put("installUrl", kotlinx.serialization.json.JsonPrimitive(it)) }; message?.let { put("message", kotlinx.serialization.json.JsonPrimitive(it)) } }
        assertNull(card(checks = fake.checksOf("p1")).testBuild)
        assertEquals("Test build 1.4.0-test", card(checks = fake.checksOf("p1", testBuild = tb("ready", "https://example.com/a.apk"))).testBuild!!.text)
        assertEquals("https://example.com/a.apk", card(checks = fake.checksOf("p1", testBuild = tb("ready", "https://example.com/a.apk"))).testBuild!!.installUrl)
        assertEquals("Building a test build\u2026", card(checks = fake.checksOf("p1", testBuild = tb("building"))).testBuild!!.text)
        assertEquals("The signing step failed.", card(checks = fake.checksOf("p1", testBuild = tb("failed", message = "The signing step failed."))).testBuild!!.text)
        assertNull(card(checks = fake.checksOf("p1", testBuild = tb("something_new"))).testBuild)
    }

    // ---- ship

    private fun run(status: String, vararg steps: Pair<String, String>, stop: Boolean = false, message: String? = null) = ProjectParse.ship(fake.shipRun("s1", "1.4.0", status, *steps, message = message, stopRequested = stop, finishedAt = if (status == "running") null else 1_798_003_900_000))!!

    @Test fun `a running ship takes the card's place, and so does one that did not finish`() {
        val live = p(fake.project("p1", "Soda tracker", state = "working", files = 5, ship = fake.shipRun("s1", "1.4.0", "running", "Merge" to "done", "Name it" to "running")))
        assertEquals(CardUi.Kind.Ship, ChangesLogic.card(live, null, null, true).kind)
        val failed = p(fake.project("p1", "Soda tracker", state = "needs_you", detail = "ship_failed", files = 5, ship = fake.shipRun("s1", "1.4.0", "failed", "Merge" to "done", "Publish" to "failed")))
        assertEquals(CardUi.Kind.Ship, ChangesLogic.card(failed, null, null, false).kind)
        // Once the server has moved the project on (files changed, or shipped), the ordinary card is back.
        val moved = p(fake.project("p1", "Soda tracker", state = "ready_to_ship", files = 5, checks = "passed", ship = fake.shipRun("s1", "1.4.0", "failed", "Merge" to "done", "Publish" to "failed")))
        assertEquals(CardUi.Kind.Changes, ChangesLogic.card(moved, null, null, false).kind)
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
        assertEquals("One-page layout · 5 files changed", ProjectLogic.subtitle(ready(), "One-page layout", false))
    }
}

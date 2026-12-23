package dev.dickey.hearth.projects

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.FakeProjects
import dev.dickey.hearth.feature.projects.CardActions
import dev.dickey.hearth.feature.projects.ChangeFileScreen
import dev.dickey.hearth.feature.projects.ChangeFileUi
import dev.dickey.hearth.feature.projects.ChangesCard
import dev.dickey.hearth.feature.projects.ChangesListScreen
import dev.dickey.hearth.feature.projects.ChangesListUi
import dev.dickey.hearth.feature.projects.ChangesLogic
import dev.dickey.hearth.feature.projects.CheckAction
import dev.dickey.hearth.feature.projects.ChecksActions
import dev.dickey.hearth.feature.projects.ChecksScreen
import dev.dickey.hearth.feature.projects.ShipLine
import dev.dickey.hearth.feature.projects.ShipSheetActions
import dev.dickey.hearth.feature.projects.ShipSheetContent
import dev.dickey.hearth.feature.projects.ShipSheetUi
import dev.dickey.hearth.feature.shell.ChatHeader
import dev.dickey.hearth.feature.shell.ChatHeaderUi
import dev.dickey.hearth.model.ChangedFile
import dev.dickey.hearth.model.ProjectParse
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.ZoneId

/** Projects, parts 4 and 6 on screen: the Changes card, the diff pages, the checks page, the Ship sheet and the ship card. Invented data only. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h1000dp-xxhdpi")
class ChangesScreensTest {
    @get:Rule val rule = createComposeRule()
    private val fake = FakeProjects()
    private val utc = ZoneId.of("UTC")
    private var theme by mutableStateOf(ThemeChoice.Dark)
    private fun p(o: JsonObject) = ProjectParse.project(o)!!
    private fun show(height: Int = 420, width: Int = 360, pad: Boolean = true, content: @Composable () -> Unit) {
        rule.setContent { HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.size(width.dp, height.dp).background(Hearth.colors.background).padding(if (pad) 16.dp else 0.dp)) { content() } } }
    }
    private fun shoot(name: String) {
        theme = ThemeChoice.Dark; rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/projects/$name-dark.png", RoborazziOptions())
        theme = ThemeChoice.Light; rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/projects/$name-light.png", RoborazziOptions())
        theme = ThemeChoice.Dark; rule.waitForIdle()
    }
    private fun gone(text: String) = assertEquals("\"$text\" should not be on screen", 0, rule.onAllNodes(hasText(text)).fetchSemanticsNodes().size)

    private fun ready(checks: String = "passed", source: String = "command") = p(fake.project("p1", "Soda tracker", state = "ready_to_ship", files = 5, additions = 212, deletions = 40, checks = checks, checksSummary = "42 tests · 2 min", checksSource = source, shipped = "1.3.2"))
    private fun changes() = ProjectParse.changes(fake.changesOf("p1", fake.file("screens/Tracker.kt", 148, 31), fake.file("app/src/main/java/dev/example/feature/settings/NotificationQuiet.kt", 40, 0, status = "added"), fake.file("logo.png", 0, 0, binary = true), fake.file("screens/History.kt", 22, 9), fake.file("screens/WeekStrip.kt", 2, 0, status = "renamed", oldPath = "old/Week.kt")))
    private fun card(checks: JsonObject?, project: dev.dickey.hearth.model.Project = ready(), working: Boolean = false, saved: Long? = null, noPlan: Boolean = false) = ChangesLogic.card(project, changes(), checks?.let(ProjectParse::checks), working, saved, noPlan, zone = utc)

    // ---- the card

    @Test fun `card - passed, with a test build and Ship`() {
        var did = ""
        val tb = buildJsonObject { put("status", JsonPrimitive("ready")); put("version", JsonPrimitive("1.4.0-test")); put("installUrl", JsonPrimitive("https://example.com/soda.apk")) }
        show { ChangesCard(card(fake.checksOf("p1", testBuild = tb)), CardActions(onDiff = { did = "diff" }, onShip = { did = "ship" }, onFile = { did = it.path }, onInstall = { did = it })) }
        rule.onNodeWithText("Checks passed").assertIsDisplayed()
        rule.onNodeWithText("3 more files").assertIsDisplayed()
        rule.onNodeWithText("screens/Tracker.kt").performClick(); assertEquals("screens/Tracker.kt", did)
        rule.onNodeWithText("Install").performClick(); assertEquals("https://example.com/soda.apk", did)
        rule.onNodeWithText("View diff").performClick(); assertEquals("diff", did)
        rule.onNodeWithContentDescription("Ship. Opens the plan first; nothing happens yet.").performClick(); assertEquals("ship", did)
        shoot("card-passed")
    }

    @Test fun `card - failed, names what failed and offers Fix the checks, not Ship`() {
        var did = ""
        show(height = 480) { ChangesCard(card(fake.checksOf("p1", status = "failed", summary = "2 of 44 tests failed", failures = listOf("Week starting Sunday counts 7 days", "Total survives a midnight entry")), ready("failed")), CardActions(onFix = { did = "fix" })) }
        rule.onNodeWithText("Checks failed").assertIsDisplayed(); rule.onNodeWithText("Total survives a midnight entry").assertIsDisplayed()
        rule.onNodeWithText("Fix the checks").performClick(); assertEquals("fix", did)
        gone("Ship")
        shoot("card-failed")
    }

    @Test fun `card - not checked since the last change, with Run checks`() {
        var did: CheckAction? = null
        show { ChangesCard(card(fake.checksOf("p1", status = "unknown", stale = true, reason = "stale", last = "passed", summary = null), ready("unknown")), CardActions(onCheck = { did = it })) }
        rule.onNodeWithText("They passed before the latest change. Ship appears when they pass again.").assertIsDisplayed()
        rule.onNodeWithText("Run checks").performClick(); assertEquals(CheckAction.Run, did)
        gone("Ship"); gone("Checks passed")
        shoot("card-stale")
    }

    @Test fun `card - a command waiting for an OK`() {
        var did: CheckAction? = null
        show(height = 460) { ChangesCard(card(fake.checksOf("p1", status = "unknown", reason = "not_accepted", accepted = false, summary = null), ready("unknown")), CardActions(onCheck = { did = it })) }
        rule.onNodeWithText("Checks are waiting for your OK").assertIsDisplayed()
        rule.onNodeWithText("Review").performClick(); assertEquals(CheckAction.Review, did)
        gone("Ship")
        shoot("card-not-accepted")
    }

    @Test fun `card - checks running, no checks, working, saved copy, set up shipping`() {
        var ui by mutableStateOf(card(fake.checksOf("p1", status = "running", summary = null), ready("running")))
        show { ChangesCard(ui, CardActions()) }
        rule.onNodeWithText("Checks running").assertIsDisplayed(); gone("Ship"); shoot("card-checks-running")
        ui = card(fake.checksOf("p1", status = "unknown", source = "none", reason = "not_set_up", command = null, summary = null), ready("unknown", "none")); rule.waitForIdle()
        rule.onNodeWithText("No checks set up").assertIsDisplayed(); rule.onNodeWithText("nothing is tested").assertIsDisplayed(); rule.onNodeWithText("Ship").assertIsDisplayed(); shoot("card-no-checks")
        ui = card(fake.checksOf("p1"), p(fake.project("p1", "Soda tracker", state = "working", files = 5)), working = true); rule.waitForIdle()
        rule.onNodeWithText("Working in these files").assertIsDisplayed(); gone("Ship"); shoot("card-working")
        ui = card(fake.checksOf("p1"), saved = 1_798_003_600_000); rule.waitForIdle()
        rule.onNodeWithText("connecting\u2026").assertIsDisplayed()
        rule.onNodeWithContentDescription("Ship, not available: saved copy").assertIsNotEnabled(); rule.onNodeWithText("View diff").assertIsNotEnabled(); shoot("card-saved-copy")
        ui = card(fake.checksOf("p1"), noPlan = true); rule.waitForIdle()
        rule.onNodeWithText("Set up shipping").assertIsDisplayed(); gone("Ship")
    }

    @Test fun `card - nothing changed is one grey line, and a folder without history says so`() {
        var ui by mutableStateOf(ChangesLogic.card(p(fake.project("p1", "Soda tracker", files = 0, shipped = "1.3.2")), null, null, false, zone = utc))
        show(height = 160) { ChangesCard(ui, CardActions()) }
        rule.onNodeWithText("Nothing waiting to ship", substring = true).assertIsDisplayed()
        ui = ChangesLogic.card(ready(), ProjectParse.changes(fake.changesOf("p1", isRepo = false)), null, false); rule.waitForIdle()
        rule.onNodeWithText("This project\u2019s folder keeps no history, so Hearth can\u2019t show what changed or ship it.").assertIsDisplayed()
        gone("View diff"); gone("No changes")
        shoot("card-no-repo")
    }

    @Test fun `card - large font on a small phone stacks the buttons`() {
        rule.setContent {
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(3f, 1.8f)) {
                HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.size(320.dp, 760.dp).background(Hearth.colors.background).padding(12.dp)) { ChangesCard(card(fake.checksOf("p1", status = "failed", summary = "2 of 44 tests failed", failures = listOf("Week starting Sunday counts 7 days")), ready("failed")), CardActions()) } }
            }
        }
        rule.onNodeWithText("Fix the checks").assertIsDisplayed(); rule.onNodeWithText("View diff").assertIsDisplayed()
        shoot("card-failed-large-font")
    }

    // ---- ship

    private fun run(status: String, vararg steps: Pair<String, String>, stop: Boolean = false, message: String? = null): JsonObject {
        val base = fake.shipRun("s1", "1.4.0", status, *steps, message = message, stopRequested = stop, finishedAt = if (status == "running") null else 1_798_003_900_000)
        // The step in progress has a start time, as the server sends it.
        return JsonObject(base + ("steps" to buildJsonArray { (base["steps"] as kotlinx.serialization.json.JsonArray).forEach { s -> s as JsonObject; add(if ((s["status"] as JsonPrimitive).content == "running") JsonObject(s + ("startedAt" to JsonPrimitive(1_798_003_800_000))) else s) } }))
    }
    private val four = arrayOf("Merge the 5 changed files into the main copy", "Name it version 1.4.0", "Build the release", "Publish it")

    @Test fun `ship card - running, with Stop above the message box`() {
        var stopped = false
        val r = run("running", four[0] to "done", four[1] to "done", four[2] to "running", four[3] to "pending")
        val project = p(fake.project("p1", "Soda tracker", state = "working", files = 5, ship = r))
        val now = 1_798_003_800_000L + 130_000
        show { Column { ChangesCard(ChangesLogic.card(project, null, null, false), CardActions(), now); ShipLine(project.ship!!, now, false) { stopped = true } } }
        rule.onNodeWithText("SHIPPING").assertIsDisplayed()
        rule.onNodeWithContentDescription("Step 3 of 4: Build the release, in progress, 2 min").assertIsDisplayed()
        rule.onNodeWithText("Shipping · 2 min").assertIsDisplayed()
        rule.onNodeWithContentDescription("Stop shipping after the current step.").performClick(); assertTrue(stopped)
        gone("Ship again"); gone("View diff")
        shoot("ship-running")
    }

    @Test fun `ship card - failed says which step, what is done, and what did not run`() {
        var did = ""
        val project = p(fake.project("p1", "Soda tracker", state = "needs_you", detail = "ship_failed", files = 5, ship = run("failed", four[0] to "done", four[1] to "done", four[2] to "failed", four[3] to "skipped", message = "Step 3 failed.")))
        show(height = 560) { ChangesCard(ChangesLogic.card(project, null, null, false), CardActions(onShip = { did = "again" }, onOutput = { did = it })) }
        rule.onNodeWithText("SHIPPING FAILED").assertIsDisplayed()
        rule.onNodeWithText("Step 3 failed: Build the release.").assertIsDisplayed()
        rule.onNodeWithText("Steps 1 and 2 are done and were not undone. Nothing after step 3 ran.").assertIsDisplayed()
        rule.onNodeWithText("Show output").performClick(); assertEquals("error: could not publish", did)
        rule.onNodeWithText("Ship again").performClick(); assertEquals("again", did)
        shoot("ship-failed")
    }

    @Test fun `ship card - stopped and stopping`() {
        var project by mutableStateOf(p(fake.project("p1", "Soda tracker", state = "needs_you", detail = "ship_stopped", files = 5, ship = run("stopped", four[0] to "done", four[1] to "skipped", four[2] to "skipped", four[3] to "skipped"))))
        show(height = 520) { Column { ChangesCard(ChangesLogic.card(project, null, null, false), CardActions()); project.ship?.let { ShipLine(it, 1_798_003_900_000, false) {} } } }
        rule.onNodeWithText("You stopped it after step 1. Step 1 is done and was not undone.").assertIsDisplayed()
        shoot("ship-stopped")
        project = p(fake.project("p1", "Soda tracker", state = "working", files = 5, ship = run("running", four[0] to "done", four[1] to "running", four[2] to "pending", four[3] to "pending", stop = true))); rule.waitForIdle()
        rule.onNodeWithText("STOPPING").assertIsDisplayed()
        rule.onNodeWithText("Stopping when \u201cName it version 1.4.0\u201d finishes").assertIsDisplayed()
        gone("Stop")
        shoot("ship-stopping")
    }

    private fun plan(canShip: Boolean = true, version: String? = "1.4.0", blockers: List<Pair<String, String>> = emptyList(), warnings: List<String> = emptyList()) = ProjectParse.plan(JsonObject(fake.plan("pl", canShip, version, blockers,
        four[0] to "git checkout main && git merge --no-ff one-page", four[1] to "git tag v1.4.0", four[2] to "./gradlew assembleRelease", four[3] to "git push origin main v1.4.0") + ("warnings" to buildJsonArray { warnings.forEach { add(JsonPrimitive(it)) } })))!!

    @Test fun `ship sheet - exactly the steps, with the commands on request`() {
        var s by mutableStateOf(ShipSheetUi(loading = false, plan = plan(), version = "1.4.0"))
        var did = ""
        show(height = 640, pad = false) { ShipSheetContent("Soda tracker", s, ShipSheetActions(onShip = { did = "ship" }, onCommands = { s = s.copy(commands = it) }, onCancel = { did = "cancel" })) }
        rule.onNodeWithText("Ship Soda tracker?").assertIsDisplayed()
        rule.onNodeWithText("Hearth will do exactly this, in order:").assertIsDisplayed()
        rule.onNodeWithText("Nothing else is touched. You can stop it between steps.").assertIsDisplayed()
        gone("git tag v1.4.0")
        shoot("ship-confirm")
        rule.onNodeWithText("Show commands").performClick()
        rule.onNodeWithText("git tag v1.4.0").assertIsDisplayed(); rule.onNodeWithText("git push origin main v1.4.0").assertIsDisplayed()
        shoot("ship-confirm-commands")
        rule.onNodeWithContentDescription("Ship version 1.4.0. Starts now.").performClick(); assertEquals("ship", did)
        rule.onNodeWithText("Cancel").performClick(); assertEquals("cancel", did)
    }

    @Test fun `ship sheet - a warning, blocked, no plan, out of date, the version, and loading`() {
        var s by mutableStateOf(ShipSheetUi(loading = false, plan = plan(warnings = listOf("No checks are set up for this project, so nothing is tested first."))))
        var asked: String? = "-"; var did = ""
        show(height = 640, pad = false) { ShipSheetContent("Soda tracker", s, ShipSheetActions(onPlan = { asked = it }, onAgents = { did = "agents" }, onVersion = { s = s.copy(version = it) })) }
        rule.onNodeWithText("No checks are set up for this project, so nothing is tested first.").assertIsDisplayed(); shoot("ship-confirm-warning")
        s = ShipSheetUi(loading = false, plan = plan(canShip = false, blockers = listOf("uncommitted_changes" to "3 changed files are not saved yet, and these steps would leave them behind."))); rule.waitForIdle()
        rule.onNodeWithText("Can\u2019t ship yet").assertIsDisplayed(); rule.onNodeWithText("This is what Ship will do once that is sorted.").assertIsDisplayed(); gone("Ship 1.4.0"); shoot("ship-blocked")
        s = ShipSheetUi(loading = false, noPlan = "AGENTS.md describes shipping in words only. Add the exact commands under How to ship."); rule.waitForIdle()
        rule.onNodeWithText("No safe way to ship yet").assertIsDisplayed(); rule.onNodeWithText("Nothing was changed.").assertIsDisplayed()
        rule.onNodeWithText("Open AGENTS.md").performClick(); assertEquals("agents", did); shoot("ship-no-plan")
        s = ShipSheetUi(loading = false, plan = plan(), stale = "Files changed after the plan was made, so nothing was shipped."); rule.waitForIdle()
        rule.onNodeWithText("This plan is out of date").assertIsDisplayed(); gone("Ship 1.4.0")
        rule.onNodeWithText("Make a new plan").performClick(); assertEquals("1.4.0", asked); shoot("ship-stale")
        s = ShipSheetUi(loading = false, plan = plan(canShip = false, version = null, blockers = listOf("version_needed" to "Say which version this is.")), askVersion = true, version = "1.0"); rule.waitForIdle()
        rule.onNodeWithText("This project has never shipped, so there is no last version to count up from.").assertIsDisplayed()
        rule.onNodeWithText("Show the plan").assertIsNotEnabled()
        s = s.copy(version = "1.0.0"); rule.waitForIdle()
        rule.onNodeWithText("Show the plan").performClick(); assertEquals("1.0.0", asked); shoot("ship-version-needed")
        s = ShipSheetUi(loading = false, problem = "Couldn\u2019t make a plan: no connection. Nothing was changed."); rule.waitForIdle()
        rule.onNodeWithText("Couldn\u2019t make a plan: no connection. Nothing was changed.").assertIsDisplayed(); rule.onNodeWithText("Try again").assertIsDisplayed()
        s = ShipSheetUi(loading = true); rule.waitForIdle()
        rule.onNodeWithText("Working out the exact steps").assertIsDisplayed(); rule.onNodeWithText("Ship").assertIsNotEnabled()
    }

    // ---- the diff pages

    @Test fun `changes - the list, most changed first`() {
        var opened: ChangedFile? = null
        show(height = 700, pad = false) { ChangesListScreen(ChangesListUi("Soda tracker", changes(), source = "github"), {}, { opened = it }, {}) }
        rule.onNodeWithText("Soda tracker · 5 files · +212 \u221240").assertIsDisplayed()
        rule.onNodeWithText("Not text").assertIsDisplayed(); rule.onNodeWithText("screens/ · was Week.kt").assertIsDisplayed()
        rule.onNodeWithText("Compared with the main copy", substring = true).assertIsDisplayed()
        rule.onNodeWithText("Tracker.kt").performClick(); assertEquals("screens/Tracker.kt", opened?.path)
        shoot("diff-list")
    }

    @Test fun `changes - changed underneath, loading and failed`() {
        var ui by mutableStateOf(ChangesListUi("Soda tracker", changes(), moved = true, working = true))
        var reloaded = 0
        show(height = 700, pad = false) { ChangesListScreen(ui, {}, {}, { reloaded++ }) }
        rule.onNodeWithText("The files changed while you were reading. Hearth is still working in this project.").assertIsDisplayed()
        rule.onNodeWithText("Reload").performClick(); assertEquals(1, reloaded); shoot("diff-list-changed")
        ui = ChangesListUi("Soda tracker", null, problem = "The server didn\u2019t answer."); rule.waitForIdle()
        rule.onNodeWithText("Couldn\u2019t load the changes\nThe server didn\u2019t answer.").assertIsDisplayed()
        rule.onNodeWithText("Try again").performClick(); assertEquals(2, reloaded)
        ui = ChangesListUi("Soda tracker", ProjectParse.changes(fake.changesOf("p1", isRepo = false))); rule.waitForIdle()
        rule.onNodeWithText("This project\u2019s folder keeps no history, so Hearth can\u2019t show what changed or ship it.").assertIsDisplayed()
    }

    private val diffText = "@@ -10,7 +12,9 @@ class Tracker\n     val cans = remember { mutableStateOf(0) }\n-    Row {\n-        Text(\"Cans\")\n+    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).semantics(mergeDescendants = true) { contentDescription = \"Cans today\" }) {\n+        Text(\"Cans today\")\n+        Text(cans.value.toString())\n     }\n@@ -60,3 +64,3 @@\n fun total() {\n-    return 1\n+    return cans.sum()\n }\n"
    private fun fileUi(f: ChangedFile, diff: String, binary: Boolean = false, truncated: Boolean = false) = ChangeFileUi(f, ProjectParse.diff(fake.diffOf("p1", f.path, diff, f.status, binary, truncated)), index = 2, count = 5, previous = "History.kt", next = "Totals.kt")

    @Test fun `file - places, folded stretches, wrapped lines, and the bar to step through`() {
        var step = 0
        show(height = 760, pad = false) { ChangeFileScreen(fileUi(ChangedFile("screens/Tracker.kt", "modified", 4, 3, false, null), diffText), {}, {}, { step = it }) }
        rule.onNodeWithText("Lines 12 to 20").assertIsDisplayed(); rule.onNodeWithText("11 lines not changed").assertIsDisplayed(); rule.onNodeWithText("43 lines not changed").assertIsDisplayed()
        rule.onNodeWithContentDescription("Added:     return cans.sum()").assertIsDisplayed(); rule.onNodeWithContentDescription("Removed:     return 1").assertIsDisplayed()
        rule.onNodeWithText("3 of 5").assertIsDisplayed()
        rule.onNodeWithContentDescription("Next file, Totals.kt").performClick(); assertEquals(1, step)
        rule.onNodeWithContentDescription("Previous file, History.kt").performClick(); assertEquals(-1, step)
        shoot("diff-file")
    }

    @Test fun `file - new, deleted, not text, renamed only, very large, cut short, gone`() {
        var ui by mutableStateOf(fileUi(ChangedFile("notes.txt", "untracked", 3, 0, false, null), "@@ -0,0 +1,3 @@\n+Buy cans\n+Count cans\n+Recycle cans\n"))
        show(height = 620, pad = false) { ChangeFileScreen(ui, {}, {}, {}) }
        rule.onNodeWithText("New file · every line is new").assertIsDisplayed(); rule.onNodeWithText("top folder · new file · 3 lines").assertIsDisplayed(); shoot("diff-new")
        ui = fileUi(ChangedFile("old/Week.kt", "deleted", 0, 2, false, null), "@@ -1,2 +0,0 @@\n-fun week() = 7\n-fun days() = week()\n"); rule.waitForIdle()
        rule.onNodeWithText("This file is gone. Its 2 lines are folded.").assertIsDisplayed(); gone("fun week() = 7"); shoot("diff-deleted")
        rule.onNodeWithText("Show what was removed").performClick(); rule.onNodeWithContentDescription("Removed: fun week() = 7").assertIsDisplayed()
        ui = fileUi(ChangedFile("logo.png", "modified", 0, 0, true, null), "", binary = true); rule.waitForIdle()
        rule.onNodeWithText("logo.png changed, but it is a picture or another file with nothing to read line by line.").assertIsDisplayed(); shoot("diff-binary")
        ui = fileUi(ChangedFile("screens/WeekStrip.kt", "renamed", 0, 0, false, "old/Week.kt"), ""); rule.waitForIdle()
        rule.onNodeWithText("Renamed · it was old/Week.kt").assertIsDisplayed(); rule.onNodeWithText("Renamed only. Nothing inside changed.").assertIsDisplayed()
        ui = fileUi(ChangedFile("data/big.json", "modified", 450, 0, false, null), "@@ -1,0 +1,450 @@\n" + (1..450).joinToString("\n") { "+row $it" }, truncated = true); rule.waitForIdle()
        rule.onNodeWithText("450 lines changed in this file. It is folded so the others stay quick to read.").assertIsDisplayed()
        rule.onNodeWithText("The rest of this file is too long to show on the phone. The numbers at the top count all of it.").assertIsDisplayed(); shoot("diff-big")
        rule.onNodeWithText("Show the changes").performClick(); rule.onNodeWithContentDescription("Added: row 1").assertIsDisplayed()
        ui = fileUi(ChangedFile("a.min.js", "modified", 1, 0, false, null), "@@ -1,0 +1,1 @@\n+" + "x".repeat(4312)); rule.waitForIdle()
        rule.onNodeWithText("Show 3,912 more characters").assertIsDisplayed()
        ui = ChangeFileUi(null, gone = true); rule.waitForIdle()
        rule.onNodeWithText("This file no longer has changes.").assertIsDisplayed(); rule.onNodeWithText("Back to the list").assertIsDisplayed()
        ui = ChangeFileUi(ChangedFile("a.kt", "modified", 1, 0, false, null), null, problem = "No connection."); rule.waitForIdle()
        rule.onNodeWithText("Couldn\u2019t load the changes\nNo connection.").assertIsDisplayed()
    }

    // ---- checks

    @Test fun `checks page - a command from AGENTS_md runs only after it was read`() {
        var accepted: Pair<String, String>? = null
        show(height = 700, pad = false) { ChecksScreen("Soda tracker", ProjectParse.checks(fake.checksOf("p1", status = "unknown", reason = "not_accepted", accepted = false, command = "npm ci\nnpm test", summary = null)), false, null, false, false, false, ChecksActions(onAccept = { k, c -> accepted = k to c })) }
        rule.onNodeWithText("Waiting for your OK").assertIsDisplayed(); rule.onNodeWithText("npm ci\nnpm test").assertIsDisplayed()
        gone("Run checks")
        rule.onNodeWithText("This command may run").performClick(); assertEquals("checks" to "npm ci\nnpm test", accepted)
        shoot("checks-not-accepted")
    }

    @Test fun `checks page - failed, with names, output and Run checks`() {
        var ran = false
        show(height = 760, pad = false) { ChecksScreen("Soda tracker", ProjectParse.checks(fake.checksOf("p1", status = "failed", summary = "2 of 44 tests failed", failures = listOf("Week starting Sunday counts 7 days", "Total survives a midnight entry"), output = "> npm test\n\n  42 passing\n  2 failing\n")), false, null, false, false, false, ChecksActions(onRun = { ran = true })) }
        rule.onNodeWithText("Checks failed").assertIsDisplayed(); rule.onNodeWithText("Total survives a midnight entry").assertIsDisplayed()
        rule.onNodeWithText("Run checks").performClick(); assertTrue(ran)
        shoot("checks-failed")
    }

    @Test fun `checks page - none set up says how to add one, and unknown is not passed`() {
        var did = ""
        show(height = 600, pad = false) { ChecksScreen("Soda tracker", ProjectParse.checks(fake.checksOf("p1", status = "unknown", source = "none", command = null, reason = "not_set_up", summary = "No checks are set up for this project.")), false, null, false, false, false, ChecksActions(onAgents = { did = "agents" })) }
        rule.onNodeWithText("No checks set up").assertIsDisplayed(); gone("Checks passed")
        rule.onNodeWithText("Open AGENTS.md").performClick(); assertEquals("agents", did)
    }

    // ---- the chat header

    @Test fun `chat header - the project, then the chat and what is going on`() {
        var tapped = false
        show(height = 120, pad = false) { ChatHeader(ChatHeaderUi(id = "c1", title = "Soda tracker", subtitle = "One-page layout · 5 files changed", onTitle = { tapped = true })) }
        rule.onNodeWithText("Soda tracker").assertIsDisplayed(); rule.onNodeWithText("One-page layout · 5 files changed").assertIsDisplayed()
        rule.onNodeWithText("Soda tracker").performClick(); assertTrue(tapped)
        shoot("chat-header")
    }
}

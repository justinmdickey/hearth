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
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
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
import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.feature.chat.ChatActions
import dev.dickey.hearth.feature.chat.Composer
import dev.dickey.hearth.feature.chat.ComposerState
import dev.dickey.hearth.feature.projects.ChangeFileScreen
import dev.dickey.hearth.feature.projects.ChangeFileUi
import dev.dickey.hearth.feature.projects.ChangesListScreen
import dev.dickey.hearth.feature.projects.ChangesListUi
import dev.dickey.hearth.feature.projects.ChangesLogic
import dev.dickey.hearth.feature.projects.ChecksActions
import dev.dickey.hearth.feature.projects.ChecksScreen
import dev.dickey.hearth.feature.projects.ChatLine
import dev.dickey.hearth.feature.projects.ProjectPage
import dev.dickey.hearth.feature.projects.ProjectPageActions
import dev.dickey.hearth.feature.projects.ProjectPageUi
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
import dev.dickey.hearth.ui.theme.HearthType
import dev.dickey.hearth.ui.theme.ThemeChoice
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.assertIsEnabled
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.ZoneId

/** Projects, parts 4 and 6 on screen: the line above the message box, the diff pages, the checks page, the Ship sheet, and Ship on the project page. Invented data only. */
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
    private fun page(project: dev.dickey.hearth.model.Project, checks: JsonObject? = null, noPlan: Boolean = false, offline: Boolean = false, fixIn: String? = "One-page layout", now: Long = at, stopping: Boolean = false, shipNotice: String? = null) =
        ProjectPageUi(project, listOf(ChatSummary("c1", "One-page layout", lastAt = at)), now = now, today = java.time.LocalDate.of(2026, 12, 23), offer = ChangesLogic.offer(project, null, checks?.let(ProjectParse::checks), noPlan), offline = offline, fixIn = fixIn, stopping = stopping, shipNotice = shipNotice)
    private val at = 1_798_003_600_000L

    // ---- the line above the message box

    /** The end of a chat, the line, and the message box under it. */
    @Composable private fun chatEnd(line: @Composable () -> Unit) = Column(Modifier.size(360.dp, 260.dp), verticalArrangement = androidx.compose.foundation.layout.Arrangement.Bottom) {
        androidx.compose.material3.Text("The week now starts on Sunday, and the total survives midnight.", style = HearthType.body, color = Hearth.colors.text, modifier = Modifier.padding(16.dp))
        line()
        Composer(ComposerState(), null, offline = false, a = ChatActions())
    }

    @Test fun `line - every state, and all of it opens the project`() {
        var project by mutableStateOf(ready("unknown")); var opened = 0
        show(height = 260, pad = false) { chatEnd { ChangesLogic.chatLine(project)?.let { ChatLine(it) { opened++ } } } }
        rule.onNodeWithText("5 files changed").assertIsDisplayed().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(360.dp)
        shoot("line-changes")
        project = ready("running"); rule.waitForIdle(); rule.onNodeWithText("5 files changed · Checks running").assertIsDisplayed(); shoot("line-checks-running")
        project = ready(); rule.waitForIdle(); rule.onNodeWithText("5 files changed · Ready to ship").assertIsDisplayed(); gone("Ship"); shoot("line-ready")
        project = ready("failed"); rule.waitForIdle(); rule.onNodeWithText("5 files changed · Checks failed").assertIsDisplayed(); shoot("line-failed")
        project = p(fake.project("p1", "Soda tracker", files = 0, ship = run("done", four[0] to "done"))); rule.waitForIdle(); rule.onNodeWithText("Shipped 1.4.0").assertIsDisplayed(); shoot("line-shipped")
        project = p(fake.project("p1", "Soda tracker", state = "needs_you", detail = "ship_failed", files = 5, ship = run("failed", four[0] to "failed"))); rule.waitForIdle(); rule.onNodeWithText("Shipping failed").assertIsDisplayed(); shoot("line-ship-failed")
        project = p(fake.project("p2", "Recipes", state = "ready_to_ship", files = 3, checksSource = "none")); rule.waitForIdle(); gone("3 files changed"); shoot("line-nothing-to-ship")
        // Tapped last: a tap leaves its ripple in the pictures.
        project = ready("unknown"); rule.waitForIdle(); rule.onNodeWithText("5 files changed").performClick(); assertEquals(1, opened)
        project = ready("failed"); rule.waitForIdle(); rule.onNodeWithText("5 files changed · Checks failed").performClick(); assertEquals(2, opened)
    }

    @Test fun `line - shipping, the text opens the project and Stop is its own target`() {
        var stopped = false; var opened = 0
        val r = ProjectParse.ship(run("running", four[0] to "done", four[1] to "running"))!!.copy(startedAt = at)
        show(height = 260, pad = false) { chatEnd { ShipLine(r, at + 130_000, false, onOpen = { opened++ }) { stopped = true } } }
        rule.onNodeWithText("Shipping · 2 min").assertIsDisplayed()
        shoot("line-shipping")
        rule.onNodeWithContentDescription("Stop shipping after the current step.").performClick(); assertTrue(stopped); assertEquals(0, opened)
        stopped = false
        rule.onNodeWithText("Shipping · 2 min").performClick(); assertEquals(1, opened); assertFalse(stopped)
    }

    // ---- what the card did, on the project page

    @Test fun `project page - Ship when the checks passed, off without a connection`() {
        var did = ""; var ui by mutableStateOf(page(ready(), fake.checksOf("p1")))
        show(height = 980, pad = false) { ProjectPage(ui, ProjectPageActions(onShip = { did = "ship" }, onChanges = { did = "changes" }, onChecks = { did = "checks" })) }
        rule.onNodeWithText("Ship").performClick(); assertEquals("ship", did)
        rule.onNodeWithText("5 files changed").performClick(); assertEquals("changes", did)
        rule.onNodeWithContentDescription("Checks, Passed").performClick(); assertEquals("checks", did)
        shoot("page-ready")
        ui = page(ready(), fake.checksOf("p1"), noPlan = true); rule.waitForIdle()
        gone("Ship"); did = ""; rule.onNodeWithText("Set up shipping").performClick(); assertEquals("ship", did)
        ui = page(ready(), fake.checksOf("p1"), offline = true); rule.waitForIdle(); gone("Ship")
        ui = page(ready("unknown"), fake.checksOf("p1", status = "unknown", reason = "not_accepted", accepted = false, summary = null)); rule.waitForIdle(); gone("Ship")
        rule.onNodeWithText("Ship appears when the checks pass.").assertIsDisplayed()
    }

    @Test fun `project page - Fix the checks says which chat it goes to, and there is no Ship`() {
        var did = ""; var ui by mutableStateOf(page(ready("failed"), fake.checksOf("p1", status = "failed", summary = "2 of 44 tests failed")))
        show(height = 980, pad = false) { ProjectPage(ui, ProjectPageActions(onFix = { did = "fix" })) }
        rule.onNodeWithText("Sends what failed to \u201cOne-page layout\u201d").assertIsDisplayed()
        rule.onNodeWithText("Fix the checks").performClick(); assertEquals("fix", did); gone("Ship")
        shoot("page-failed")
        ui = ui.copy(fixIn = null); rule.waitForIdle(); gone("Fix the checks")
    }

    @Test fun `project page - what changed goes above the chats only when there is something`() {
        fun top(text: String) = rule.onNode(hasText(text, ignoreCase = true)).getUnclippedBoundsInRoot().top
        var ui by mutableStateOf(page(ready(), fake.checksOf("p1")))
        show(height = 980, pad = false) { ProjectPage(ui, ProjectPageActions()) }
        rule.onNodeWithText("Shows the plan first").assertIsDisplayed()
        assertTrue(top("5 files changed") < top("One-page layout"))
        ui = page(p(fake.project("p1", "Soda tracker", files = 0, shipped = "1.3.2"))); rule.waitForIdle()
        assertTrue(top("One-page layout") < top("Last shipped"))
        ui = page(p(fake.project("p1", "Soda tracker", state = "working", files = 0, shipped = "1.3.2", ship = run("running", four[0] to "running")))); rule.waitForIdle()
        assertTrue("a ship run is something", top("Last shipped") < top("One-page layout"))
    }

    // ---- ship

    private fun run(status: String, vararg steps: Pair<String, String>, stop: Boolean = false, message: String? = null): JsonObject {
        val base = fake.shipRun("s1", "1.4.0", status, *steps, message = message, stopRequested = stop, finishedAt = if (status == "running") null else 1_798_003_900_000)
        // The step in progress has a start time, as the server sends it.
        return JsonObject(base + ("steps" to buildJsonArray { (base["steps"] as kotlinx.serialization.json.JsonArray).forEach { s -> s as JsonObject; add(if ((s["status"] as JsonPrimitive).content == "running") JsonObject(s + ("startedAt" to JsonPrimitive(1_798_003_800_000))) else s) } }))
    }
    private val four = arrayOf("Merge the 5 changed files into the main copy", "Name it version 1.4.0", "Build the release", "Publish it")

    @Test fun `project page - a ship that is running, step by step`() {
        val r = run("running", four[0] to "done", four[1] to "done", four[2] to "running", four[3] to "pending")
        val project = p(fake.project("p1", "Soda tracker", state = "working", files = 5, ship = r))
        val now = 1_798_003_800_000L + 130_000
        var ui by mutableStateOf(page(project, now = now)); var stops = 0
        show(height = 980, pad = false) { ProjectPage(ui, ProjectPageActions(onStop = { stops++ })) }
        rule.onNodeWithText("Shipping").assertIsDisplayed()
        rule.onNodeWithContentDescription("Step 3 of 4: Build the release, in progress, 2 min").assertIsDisplayed()
        gone("Ship again"); gone("Ship")
        shoot("page-shipping")
        val stop = "Stop shipping after the current step."
        rule.onNodeWithContentDescription(stop).performClick(); assertEquals(1, stops)
        ui = page(project, now = now, stopping = true); rule.waitForIdle()
        rule.onNodeWithContentDescription(stop).assertIsNotEnabled()
        ui = page(project, now = now, shipNotice = "Couldn\u2019t stop it: no connection. It is still shipping."); rule.waitForIdle()
        rule.onNodeWithText("Couldn\u2019t stop it: no connection. It is still shipping.").assertIsDisplayed()
        rule.onNodeWithContentDescription(stop).assertIsEnabled()
        shoot("page-stop-failed")
    }

    @Test fun `project page - a failed ship says which step, what is done, and what did not run`() {
        var did = ""
        val project = p(fake.project("p1", "Soda tracker", state = "needs_you", detail = "ship_failed", files = 5, ship = run("failed", four[0] to "done", four[1] to "done", four[2] to "failed", four[3] to "skipped", message = "Step 3 failed.")))
        show(height = 980, pad = false) { ProjectPage(page(project), ProjectPageActions(onShip = { did = "again" }, onOutput = { did = it })) }
        rule.onNodeWithText("Shipping failed").assertIsDisplayed()
        rule.onNodeWithText("Step 3 failed: Build the release.").assertIsDisplayed()
        rule.onNodeWithText("Steps 1 and 2 are done and were not undone. Nothing after step 3 ran.").assertIsDisplayed()
        rule.onNodeWithText("Show output").performClick(); assertEquals("error: could not publish", did)
        rule.onNodeWithText("Ship again").performClick(); assertEquals("again", did)
        shoot("page-ship-failed")
    }

    @Test fun `project page - stopped and stopping`() {
        var project by mutableStateOf(p(fake.project("p1", "Soda tracker", state = "needs_you", detail = "ship_stopped", files = 5, ship = run("stopped", four[0] to "done", four[1] to "skipped", four[2] to "skipped", four[3] to "skipped"))))
        show(height = 1000, pad = false) { Column { ShipLine(project.ship!!, 1_798_003_900_000, false, {}) {}; ProjectPage(page(project), ProjectPageActions()) } }
        rule.onNodeWithText("You stopped it after step 1. Step 1 is done and was not undone.").assertIsDisplayed()
        project = p(fake.project("p1", "Soda tracker", state = "working", files = 5, ship = run("running", four[0] to "done", four[1] to "running", four[2] to "pending", four[3] to "pending", stop = true))); rule.waitForIdle()
        rule.onNodeWithText("Stopping").assertIsDisplayed()
        rule.onNodeWithText("Stopping when \u201cName it version 1.4.0\u201d finishes").assertIsDisplayed()
        gone("Stop")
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
        rule.onNodeWithText("Allow this command").performClick(); assertEquals("checks" to "npm ci\nnpm test", accepted)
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
        show(height = 120, pad = false) { ChatHeader(ChatHeaderUi(id = "c1", title = "Soda tracker", subtitle = "One-page layout · checks failed", onTitle = { tapped = true })) }
        rule.onNodeWithText("Soda tracker").assertIsDisplayed(); rule.onNodeWithText("One-page layout · checks failed").assertIsDisplayed()
        rule.onNodeWithText("Soda tracker").performClick(); assertTrue(tapped)
        shoot("chat-header")
    }
}

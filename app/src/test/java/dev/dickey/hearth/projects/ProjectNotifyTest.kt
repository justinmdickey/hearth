package dev.dickey.hearth.projects

import dev.dickey.hearth.FakeProjects
import dev.dickey.hearth.model.ProjectParse
import dev.dickey.hearth.notify.NotifyLogic
import org.junit.Assert.assertEquals
import org.junit.Test

/** Projects, part 8 without Android: notifications and the widget name the project, and never call checks passed unless the server did. */
class ProjectNotifyTest {
    private val fake = FakeProjects()
    private fun p(files: Int, checks: String = "unknown", source: String = "command", summary: String? = null, repo: String? = null) =
        ProjectParse.project(fake.project("p1", "Soda tracker", state = "ready_to_ship", files = files, additions = 10, deletions = 2, checks = checks, checksSummary = summary, checksSource = source, repo = repo))!!

    @Test fun `a plain chat is titled as before`() {
        assertEquals("Hearth" to "All done.", NotifyLogic.doneNote(null, "All done."))
        assertEquals("Hearth", NotifyLogic.runningTitle(null)); assertEquals("Hearth needs your OK", NotifyLogic.approvalTitle(" "))
    }

    @Test fun `a project chat is titled after the project`() {
        assertEquals("Soda tracker is working", NotifyLogic.runningTitle("Soda tracker"))
        assertEquals("Soda tracker needs your OK", NotifyLogic.approvalTitle("Soda tracker"))
        assertEquals("Personal · Soda tracker", NotifyLogic.widgetTop("Personal", "Soda tracker"))
        assertEquals("Personal", NotifyLogic.widgetTop("Personal", null)); assertEquals("Hearth", NotifyLogic.widgetTop(null, null))
    }

    @Test fun `a finished run says what the checks say`() {
        assertEquals("Soda tracker is ready to ship" to "5 files changed. Checks passed.", NotifyLogic.doneNote(p(5, "passed"), "Done."))
        assertEquals("Soda tracker: checks failed" to "2 of 42 tests failed", NotifyLogic.doneNote(p(5, "failed", summary = "2 of 42 tests failed"), "Done."))
        assertEquals("Soda tracker: checks failed" to "1 file changed. Checks failed.", NotifyLogic.doneNote(p(1, "failed"), "Done."))
        assertEquals("Soda tracker is done" to "5 files changed. Checks running.", NotifyLogic.doneNote(p(5, "running"), "Done."))
        assertEquals("Soda tracker is done" to "I looked and changed nothing.", NotifyLogic.doneNote(p(0, "passed"), "I looked and changed nothing."))
    }

    @Test fun `checks that have not run are never called passed`() {
        assertEquals("Soda tracker is done" to "5 files changed. Checks haven\u2019t run yet.", NotifyLogic.doneNote(p(5, "unknown"), "Done."))
        assertEquals("Soda tracker is ready to ship" to "5 files changed. No checks are set up.", NotifyLogic.doneNote(p(5, "unknown", source = "none", repo = "sam/soda-tracker"), "Done."))
        assertEquals("nothing to ship, so not ready to", "Soda tracker is done" to "5 files changed.", NotifyLogic.doneNote(p(5, "unknown", source = "none"), "Done."))
    }
}

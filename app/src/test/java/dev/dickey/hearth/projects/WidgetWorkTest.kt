package dev.dickey.hearth.projects

import dev.dickey.hearth.FakeProjects
import dev.dickey.hearth.model.ProjectParse
import dev.dickey.hearth.widget.WidgetState
import dev.dickey.hearth.widget.WidgetShow
import dev.dickey.hearth.widget.WidgetWork
import dev.dickey.hearth.widget.WidgetWorkLogic
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The widget's two project states: Shipping and Ready to ship. Invented data only. */
class WidgetWorkTest {
    private val fake = FakeProjects()
    private fun p(o: JsonObject) = ProjectParse.project(o)!!
    private val idle = p(fake.project("p1", "Bird log"))
    private val ready = p(fake.project("p2", "Soda tracker", state = "ready_to_ship", files = 5, checks = "passed", lastChatId = "c2"))
    private val shipping = p(fake.project("p3", "Week planner", state = "working", lastChatId = "c3",
        ship = fake.shipRun("s1", "0.9.0", "running", "Check it" to "done", "Name it" to "running", "Send it" to "pending")))

    @Test fun `shipping says which step, by number and by name`() {
        assertEquals(WidgetWork("shipping", "Week planner", "Step 2 of 3", "Name it", "c3"), WidgetWorkLogic.of(listOf(idle, ready, shipping)))
    }

    @Test fun `between two steps it names the next one, and never a step past the last`() {
        val between = p(fake.project("p4", "Week planner", state = "working", ship = fake.shipRun("s2", "0.9.0", "running", "Check it" to "done", "Name it" to "pending")))
        assertEquals("Step 2 of 2", WidgetWorkLogic.of(listOf(between))!!.main)
        val last = p(fake.project("p5", "Week planner", state = "working", ship = fake.shipRun("s3", "0.9.0", "running", "Check it" to "done", "Name it" to "done")))
        assertEquals("Step 2 of 2", WidgetWorkLogic.of(listOf(last))!!.main)
    }

    @Test fun `ready to ship counts the files and says checks passed only when they did`() {
        assertEquals(WidgetWork("ready", "Soda tracker", "5 files changed", "Checks passed · tap to open", "c2"), WidgetWorkLogic.of(listOf(idle, ready)))
        val unknown = p(fake.project("p6", "Tide clock", state = "ready_to_ship", files = 1, checks = "something_new"))
        assertEquals(WidgetWork("ready", "Tide clock", "1 file changed", "Tap to open"), WidgetWorkLogic.of(listOf(unknown)))
    }

    @Test fun `nothing shipping or ready, or only an archived project, shows nothing`() {
        assertNull(WidgetWorkLogic.of(listOf(idle)))
        assertNull(WidgetWorkLogic.of(listOf(p(fake.project("p7", "Old one", state = "ready_to_ship", files = 2, archived = true)))))
    }

    @Test fun `a chat that is working or asking is shown instead`() {
        val w = WidgetWorkLogic.of(listOf(shipping))
        assertNull(WidgetShow.work(WidgetState(WidgetState.Phase.Running, "s", work = w)))
        assertNull(WidgetShow.work(WidgetState(WidgetState.Phase.NeedsInput, "s", work = w)))
        assertEquals(w, WidgetShow.work(WidgetState(WidgetState.Phase.Idle, "s", replyLine = "Done.", work = w)))
        assertEquals(w, WidgetShow.work(WidgetState(work = w)))
    }
}

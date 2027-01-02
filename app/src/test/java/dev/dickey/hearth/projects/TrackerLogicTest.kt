package dev.dickey.hearth.projects

import dev.dickey.hearth.model.TRACKER_COLUMNS
import dev.dickey.hearth.model.TrackerColumn
import dev.dickey.hearth.model.TrackerLogic
import dev.dickey.hearth.model.TrackerParse
import dev.dickey.hearth.net.HJson
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackerLogicTest {
    private val board = HJson.parseToJsonElement(
        """{"projectId":"p1","rev":3,"updatedAt":100,"tasks":[
          {"id":"t1","projectId":"p1","title":"Sketch the board","column":"backlog"},
          {"id":"t6","projectId":"p1","title":"Ready on an older server","column":"ready"},
          {"id":"t2","projectId":"p1","title":"Build the board","column":"review","assignee":"agent-a","model":"m1","checks":"passed","reviewer":"justin"},
          {"id":"t3","projectId":"p1","title":"Failing checks","column":"review","assignee":"agent-a","checks":"failed","reviewer":"justin"},
          {"id":"t4","projectId":"p1","title":"Self review","column":"review","assignee":"agent-a","checks":"passed","reviewer":"agent-a"},
          {"id":"t5","projectId":"p1","title":"Blocked work","column":"in_progress","blocked":true,"blockedReason":"Waiting on the newer test server","checks":"running"}
        ],"agents":[{"id":"a1","name":"Worker","state":"running","task":"t5","step":"Running tests","elapsedMs":120000}]}"""
    ) as JsonObject

    @Test fun parsesBoardWithUnknownColumnsAsToDo() {
        val t = TrackerParse.tracker(board)!!
        assertEquals("p1", t.projectId); assertEquals(3L, t.rev); assertEquals(6, t.tasks.size)
        assertEquals(TrackerColumn.ToDo, t.tasks.first().column)
        assertEquals(listOf("t1", "t6"), TrackerLogic.tasksInColumn(t, TrackerColumn.ToDo).map { it.id })
        assertEquals(2, TrackerLogic.counts(t).first { it.first == TrackerColumn.ToDo }.second)
        assertEquals(listOf("To Do", "In Progress", "Review", "Done"), TRACKER_COLUMNS.map { it.label })
        assertEquals("Worker", t.agents.single().name)
        assertEquals(listOf("t2", "t3", "t4"), TrackerLogic.tasksInColumn(t, TrackerColumn.Review).map { it.id })
        assertEquals(1, TrackerLogic.counts(t).first { it.first == TrackerColumn.InProgress }.second)
    }

    @Test fun approveNeedsReviewPassingChecksAndDifferentReviewer() {
        val t = TrackerParse.tracker(board)!!
        val byId = { id: String -> t.tasks.first { it.id == id } }
        assertTrue(TrackerLogic.canApprove(byId("t2"))); assertNull(TrackerLogic.approveOffReason(byId("t2")))
        assertFalse(TrackerLogic.canApprove(byId("t3")))
        assertEquals("Approve stays off until the checks pass.", TrackerLogic.approveOffReason(byId("t3")))
        assertEquals("The reviewer must not be the assignee.", TrackerLogic.approveOffReason(byId("t4")))
        assertFalse(TrackerLogic.canApprove(byId("t1")))
    }

    @Test fun cardLineNamesAssigneeModelChecksAndBlocked() {
        val t = TrackerParse.tracker(board)!!
        assertEquals("agent-a · m1 · Checks passed", t.tasks.first { it.id == "t2" }.cardLine())
        assertEquals("Checks running · Blocked", t.tasks.first { it.id == "t5" }.cardLine())
    }
}

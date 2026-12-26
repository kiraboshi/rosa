package com.mobiinfer.demo.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import com.mobiinfer.demo.agent.ui.UiPanel
import org.junit.Test

class RunProjectionTest {

    private val call = ContentBlock.ToolCall("c1", "slow", """{"wait":true}""")

    @Test
    fun anAbortedTurnThatNeverStartedStreamingStillShows() {
        val projection = RunProjection("c")

        projection.apply(AgentEvent.MessageEnd(AgentMessage.Assistant(stopReason = StopReason.ABORTED)))

        val snapshot = projection.snapshot()
        assertEquals("c", snapshot.sessionId)
        val reply = snapshot.items.single() as RunItem.Reply
        assertEquals(StopReason.ABORTED, reply.message.stopReason)
        assertFalse(reply.streaming)
    }

    @Test
    fun closingTheRunMarksUnfinishedWork() {
        val projection = RunProjection(null)
        projection.apply(AgentEvent.MessageStart(userMessage("go")))
        projection.apply(AgentEvent.MessageStart(AgentMessage.Assistant()))
        projection.apply(AgentEvent.ToolExecutionStart("c1", "slow", call.arguments))
        assertTrue((projection.snapshot().items[1] as RunItem.Reply).streaming)
        assertEquals(ToolCallState.RUNNING, (projection.snapshot().items[2] as RunItem.ToolCall).state)

        projection.finish("Stopped")

        val snapshot = projection.snapshot()
        assertTrue(snapshot.finished)
        assertEquals("Stopped", snapshot.failure)
        assertFalse((snapshot.items[1] as RunItem.Reply).streaming)
        val tool = snapshot.items[2] as RunItem.ToolCall
        assertEquals(ToolCallState.FINISHED, tool.state)
        assertTrue(tool.isError)
        assertEquals("Interrupted", tool.result)
    }

    @Test
    fun queuedTextIsAdmittedOnceUnderItsOwnKey() {
        val projection = RunProjection(null)
        val message = userMessage("while you work")

        projection.queue(message)
        val key = (projection.snapshot().items.single() as RunItem.Prompt).key
        assertTrue((projection.snapshot().items.single() as RunItem.Prompt).queued)
        projection.apply(AgentEvent.MessageStart(message))
        projection.apply(AgentEvent.MessageEnd(message))

        val prompt = projection.snapshot().items.single() as RunItem.Prompt
        assertEquals(key, prompt.key)
        assertFalse(prompt.queued)
    }

    @Test
    fun aToolResultCarriedAsAMessageFindsItsCall() {
        val projection = RunProjection(null)
        projection.apply(AgentEvent.MessageStart(userMessage("go")))
        projection.apply(AgentEvent.MessageStart(AgentMessage.Assistant(listOf(call), stopReason = StopReason.TOOL_USE)))
        projection.apply(AgentEvent.MessageEnd(AgentMessage.Assistant(listOf(call), stopReason = StopReason.TOOL_USE)))

        projection.apply(AgentEvent.ToolExecutionStart("c1", "slow", call.arguments))
        projection.apply(AgentEvent.MessageStart(AgentMessage.ToolResult("c1", "slow", toolResultText("late"), isError = true)))

        val tool = projection.snapshot().items.last() as RunItem.ToolCall
        assertEquals(ToolCallState.FINISHED, tool.state)
        assertEquals("late", tool.result)
        assertTrue(tool.isError)
        // The reply's key is not reused by the call that follows it.
        val keys = projection.snapshot().items.map { it.key }
        assertEquals(keys.distinct(), keys)
    }

    @Test
    fun nothingChangesAfterTheEnd() {
        val projection = RunProjection(null)
        projection.apply(AgentEvent.MessageStart(userMessage("go")))
        projection.finish()

        projection.apply(AgentEvent.MessageStart(userMessage("too late")))

        assertEquals(1, projection.snapshot().items.size)
    }

    @Test
    fun aNoteIsShownOnceWithTheNextReply() {
        val projection = RunProjection(null)
        val note = "The earlier conversation was summarised to fit the context."

        projection.announceNextReply(note)
        projection.apply(AgentEvent.MessageStart(AgentMessage.Assistant()))
        assertEquals(note, (projection.snapshot().items.single() as RunItem.Reply).status)

        projection.apply(AgentEvent.MessageEnd(AgentMessage.Assistant(listOf(ContentBlock.Text("A")))))
        projection.apply(AgentEvent.MessageStart(AgentMessage.Assistant()))

        val items = projection.snapshot().items
        assertEquals(note, (items[0] as RunItem.Reply).status)
        assertNull((items[1] as RunItem.Reply).status)
    }

    @Test
    fun anErrorTheRunCarriesOnPastBecomesANote() {
        val projection = RunProjection(null)
        val error = AgentMessage.Assistant(stopReason = StopReason.ERROR, errorMessage = "the request exceeds the available context size")
        projection.apply(AgentEvent.MessageStart(error))
        projection.apply(AgentEvent.MessageEnd(error))

        projection.softenLastError("Old tool results were cut back to fit the context.")

        val reply = projection.snapshot().items.single() as RunItem.Reply
        assertEquals(StopReason.STOP, reply.message.stopReason)
        assertNull(reply.message.errorMessage)
        assertEquals("Old tool results were cut back to fit the context.", reply.status)
    }

    @Test
    fun aReplyThatDidNotFailIsLeftAsItIs() {
        val projection = RunProjection(null)
        projection.apply(AgentEvent.MessageEnd(AgentMessage.Assistant(listOf(ContentBlock.Text("Fine")))))

        projection.softenLastError("a note")

        val reply = projection.snapshot().items.single() as RunItem.Reply
        assertEquals("Fine", reply.message.text)
        assertNull(reply.status)
    }

    @Test
    fun aPanelRidesBesideTheResultOfTheCallThatShowedItAndStays() {
        val projection = RunProjection(null)
        val panel = UiPanel("Rain", "<p>Rain</p>")
        val result = AgentToolResult(listOf(ContentBlock.Text("The panel \"Rain\" is shown to the user in the chat.")), details = panel)
        projection.apply(AgentEvent.ToolExecutionStart("c1", "render_ui", call.arguments))
        projection.apply(AgentEvent.ToolExecutionEnd("c1", "render_ui", result, isError = false))
        // The loop then reports the same result as a message of its own.
        val reported = AgentMessage.ToolResult("c1", "render_ui", toolResultText(result.text))
        projection.apply(AgentEvent.MessageStart(reported))
        projection.apply(AgentEvent.MessageEnd(reported))

        val tool = projection.snapshot().items.last() as RunItem.ToolCall
        assertEquals(ToolCallState.FINISHED, tool.state)
        assertEquals(result.text, tool.result)
        assertEquals(panel, tool.ui)
    }

    @Test
    fun aCallWithoutAPanelHasNone() {
        val projection = RunProjection(null)
        projection.apply(AgentEvent.ToolExecutionStart("c1", "calculator", call.arguments))
        projection.apply(AgentEvent.ToolExecutionEnd("c1", "calculator", AgentToolResult.text("2"), isError = false))

        assertNull((projection.snapshot().items.last() as RunItem.ToolCall).ui)
    }
}

package com.mobiinfer.demo.monitor

import com.mobiinfer.demo.agent.AgentMessage
import com.mobiinfer.demo.agent.ContentBlock
import com.mobiinfer.demo.agent.RunItem
import com.mobiinfer.demo.agent.RunSnapshot
import com.mobiinfer.demo.agent.ToolCallState
import com.mobiinfer.demo.monitor.StagePane.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the stage lists, decided apart from the views that draw it. */
class StagePaneTest {

    private val run = RunSnapshot(
        sessionId = "chat-1",
        items = listOf(
            RunItem.Prompt(1, AgentMessage.User(listOf(ContentBlock.Text("what is the weather?"))), queued = false),
            RunItem.Reply(2, AgentMessage.Assistant(content = listOf(ContentBlock.Text("Looking."))), streaming = true),
            RunItem.ToolCall(3, "call_1", "web_search", """{"query":"weather"}""", ToolCallState.FINISHED, "5 results", isError = false),
            RunItem.ToolCall(4, "call_2", "render_ui", "{}", ToolCallState.RUNNING, null, isError = false),
            RunItem.ToolCall(5, "call_3", "calculator", """{"expression":"1/0"}""", ToolCallState.FINISHED, "division by zero", isError = true),
        ),
        finished = false,
    )

    @Test
    fun theRunsToolCallsAreItsStepsInOrderAndNothingElseIs() {
        assertEquals(
            listOf(
                Step("call_1", "web_search", running = false, failed = false),
                Step("call_2", "render_ui", running = true, failed = false),
                Step("call_3", "calculator", running = false, failed = true),
            ),
            StagePane.steps(run),
        )
    }

    @Test
    fun noRunOrNoCallsInItListsNothing() {
        assertTrue(StagePane.steps(null).isEmpty())
        assertTrue(StagePane.steps(run.copy(items = emptyList())).isEmpty())
        assertTrue(StagePane.steps(run.copy(items = run.items.take(2))).isEmpty())
    }

    @Test
    fun aFinishedRunKeepsItsSteps() {
        assertEquals(3, StagePane.steps(run.copy(finished = true)).size)
    }
}

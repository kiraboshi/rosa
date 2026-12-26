package com.mobiinfer.demo.agent

import com.mobiinfer.demo.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Test

class AssistantScriptTest {

    private val labels = AssistantScript.Labels(stopped = "Stopped", failed = "The agent stopped: %s")

    private fun reply(text: String, stopReason: StopReason = StopReason.STOP, error: String = "") =
        AgentMessage.Assistant(listOf(ContentBlock.Text(text)), stopReason = stopReason, errorMessage = error)

    private fun lines(snapshot: RunSnapshot) =
        AssistantScript.run(snapshot, labels).map { it.text to it.kind }

    @Test
    fun aRunBecomesLinesWithoutTheReasoning() {
        val snapshot = RunSnapshot(
            sessionId = "assistant",
            items = listOf(
                RunItem.Prompt(1, userMessage("Weather in Osaka?"), queued = false),
                RunItem.Reply(2, reply("<think>\nlet me see\n</think>\nLet me look that up."), streaming = false),
                RunItem.ToolCall(3, "c1", "web_search", "{}", ToolCallState.FINISHED, " 5 results ", isError = false),
                RunItem.ToolCall(4, "c2", "fetch_url", "{}", ToolCallState.RUNNING, null, isError = false),
                RunItem.ToolCall(5, "c3", "calculator", "{}", ToolCallState.FINISHED, "Division by zero", isError = true),
            ),
            finished = false,
        )

        assertEquals(
            listOf(
                "Weather in Osaka?" to AssistantScript.Kind.PROMPT,
                "Let me look that up." to AssistantScript.Kind.REPLY,
                "✓ web_search — 5 results" to AssistantScript.Kind.TOOL,
                "› fetch_url…" to AssistantScript.Kind.TOOL,
                "✕ calculator — Division by zero" to AssistantScript.Kind.ERROR,
            ),
            lines(snapshot),
        )
    }

    @Test
    fun aReplyThatFailedOrWasStoppedSaysSo() {
        val failed = RunSnapshot(
            "assistant",
            listOf(RunItem.Reply(1, reply("", StopReason.ERROR, "HTTP 500"), streaming = false, status = null)),
            finished = true,
        )
        assertEquals(listOf("The agent stopped: HTTP 500" to AssistantScript.Kind.ERROR), lines(failed))

        val stopped = RunSnapshot(
            "assistant",
            listOf(RunItem.Reply(1, reply("Halfway there", StopReason.ABORTED), streaming = false, status = null)),
            finished = true,
        )
        assertEquals(
            listOf("Halfway there" to AssistantScript.Kind.REPLY, "Stopped" to AssistantScript.Kind.REPLY),
            lines(stopped),
        )

        // A note of the runtime's own, such as why the run went on after an error.
        val carried = RunSnapshot(
            "assistant",
            listOf(RunItem.Reply(1, reply("", StopReason.STOP, ""), streaming = false, status = "Compact first.")),
            finished = true,
        )
        assertEquals(listOf("Compact first." to AssistantScript.Kind.REPLY), lines(carried))
    }

    @Test
    fun historyKeepsTheLastExchangesAndBeginsThemAtAQuestion() {
        val thread = listOf(
            ChatMessage.UserMessage(1, "first question"),
            ChatMessage.AiMessage(2, "<think>x</think>first answer"),
            ChatMessage.ToolCall(3, "c1", "web_search", "{}", result = "irrelevant to the tail"),
            ChatMessage.UserMessage(4, "second question, a long one ${"y".repeat(400)}"),
            ChatMessage.AiMessage(5, "second answer"),
        )

        // It all fits: everything, in order, without reasoning and without tool cards.
        assertEquals(
            listOf("first question", "first answer", "second question, a long one " + "y".repeat(400), "second answer"),
            AssistantScript.history(thread, maxChars = 1_000, more = "…").map { it.text },
        )

        // Too long: the latest exchanges, the long one shortened to what is left, and a line saying there is more.
        val longQuestion = "second question, a long one " + "y".repeat(159)
        val cut = AssistantScript.history(thread, maxChars = 200, more = "Earlier messages are in the app.")
        assertEquals(listOf("Earlier messages are in the app.", longQuestion, "second answer"), cut.map { it.text })
        assertEquals(AssistantScript.Kind.TOOL, cut.first().kind)
        assertEquals(AssistantScript.Kind.PROMPT, cut[1].kind)

        // An answer whose question had to be left out does not start the tail on its own.
        val pairs = listOf(
            ChatMessage.UserMessage(1, "q1"),
            ChatMessage.AiMessage(2, "a1"),
            ChatMessage.UserMessage(3, "second question"),
            ChatMessage.AiMessage(4, "second answer"),
        )
        assertEquals(
            listOf("Earlier messages are in the app.", "second question", "second answer"),
            AssistantScript.history(pairs, maxChars = 30, more = "Earlier messages are in the app.").map { it.text },
        )

        // A thread of answers only, or nothing at all.
        assertEquals(
            listOf("First reply", "Second reply"),
            AssistantScript.history(listOf(ChatMessage.AiMessage(1, "First reply"), ChatMessage.AiMessage(2, "Second reply")), 1_000, "…").map { it.text },
        )
        assertEquals(emptyList<String>(), AssistantScript.history(emptyList(), 1_000, "…").map { it.text })
    }

    @Test
    fun thePhaseFollowsTheLastThingTheRunDid() {
        assertEquals(AssistantScript.Phase.IDLE, AssistantScript.phase(null, "assistant"))

        fun live(vararg items: RunItem) = RunSnapshot("assistant", items.toList(), finished = false)

        assertEquals(AssistantScript.Phase.WORKING, AssistantScript.phase(live(RunItem.Prompt(1, userMessage("go"), queued = false)), "assistant"))
        assertEquals(
            AssistantScript.Phase.THINKING,
            AssistantScript.phase(live(RunItem.Reply(2, reply("<think>\nso far"), streaming = true)), "assistant"),
        )
        assertEquals(
            AssistantScript.Phase.ANSWERING,
            AssistantScript.phase(live(RunItem.Reply(2, reply("<think>\nok</think>\nHere is"), streaming = true)), "assistant"),
        )
        assertEquals(
            AssistantScript.Phase.WORKING,
            AssistantScript.phase(live(RunItem.Reply(2, reply("Looking."), streaming = false)), "assistant"),
        )
        assertEquals(
            AssistantScript.Phase.TOOL,
            AssistantScript.phase(live(RunItem.ToolCall(3, "c", "web_search", "{}", ToolCallState.RUNNING, null, false)), "assistant"),
        )

        // Somebody else's chat has the agent: not this thread's to watch.
        assertEquals(AssistantScript.Phase.BUSY, AssistantScript.phase(live(RunItem.Prompt(1, userMessage("go"), queued = false)), "other"))
        assertEquals(AssistantScript.Phase.BUSY, AssistantScript.phase(live(RunItem.Prompt(1, userMessage("go"), queued = false)), null))
        // Over and done, whoever it belonged to.
        assertEquals(AssistantScript.Phase.IDLE, AssistantScript.phase(RunSnapshot("other", emptyList(), finished = true), "assistant"))
    }
}

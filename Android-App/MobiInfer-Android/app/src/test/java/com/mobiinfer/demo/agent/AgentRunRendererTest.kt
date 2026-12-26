package com.mobiinfer.demo.agent

import com.mobiinfer.demo.ChatMessage
import com.mobiinfer.demo.agent.ui.UiPanel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentRunRendererTest {

    private val labels = AgentRunRenderer.Labels(stopped = { "Stopped" }, failed = { "The agent stopped: $it" }, fellBack = { "Answered on the device" })
    private var nextId = 101L

    private fun MutableList<ChatMessage>.draw(
        renderer: AgentRunRenderer,
        snapshot: RunSnapshot,
        promptAlreadyListed: Boolean = false,
        endedUnseen: Boolean = false,
    ): AgentRunRenderer.Change = renderer.render(this, snapshot, promptAlreadyListed, { nextId++ }, endedUnseen)

    private fun reply(key: Int, text: String, streaming: Boolean, stop: StopReason = StopReason.STOP) =
        RunItem.Reply(key, AgentMessage.Assistant(listOf(ContentBlock.Text(text)), stopReason = stop), streaming)

    private fun call(key: Int, state: ToolCallState, result: String? = null, error: Boolean = false) =
        RunItem.ToolCall(key, "c$key", "web_search", """{"query":"q"}""", state, result, error)

    private val saved =
        mutableListOf(ChatMessage.WelcomeCard(), ChatMessage.UserMessage(1, "earlier"), ChatMessage.AiMessage(2, "before"))

    private fun List<ChatMessage>.userTexts() = filterIsInstance<ChatMessage.UserMessage>().map { it.text }

    @Test
    fun aLiveRunIsDrawnOnceAndThenOnlyItsStreamingReplyMoves() {
        val renderer = AgentRunRenderer(labels)
        val messages = ArrayList(saved)
        val prompt = RunItem.Prompt(1, userMessage("go"), queued = false)
        val first = RunSnapshot("c", listOf(prompt, reply(2, "Hel", true)), finished = false)

        val drawn = messages.draw(renderer, first)

        assertTrue(drawn.structureChanged)
        assertEquals(listOf(102L), drawn.streamingIds)
        assertFalse(drawn.finished)
        assertEquals(listOf("earlier", "go"), messages.userTexts())
        val bubble = messages.last() as ChatMessage.AiMessage
        assertEquals(102L, bubble.id)
        assertEquals("Hel", bubble.text)
        assertTrue(bubble.isGenerating)

        val grown = messages.draw(renderer, first.copy(items = listOf(prompt, reply(2, "Hello", true))))

        assertFalse(grown.structureChanged)
        assertEquals(listOf(102L to "Hello"), grown.movedText)
        assertEquals("Hello", (messages.last() as ChatMessage.AiMessage).text)
        assertEquals(5, messages.size)
    }

    @Test
    fun aNewToolCallIsAStructuralChangeAndKeepsItsCard() {
        val renderer = AgentRunRenderer(labels)
        val messages = ArrayList(saved)
        val prompt = RunItem.Prompt(1, userMessage("go"), queued = false)
        val said = reply(2, "Looking.", false)
        messages.draw(renderer, RunSnapshot("c", listOf(prompt, said), finished = false))

        val running = messages.draw(renderer, RunSnapshot("c", listOf(prompt, said, call(3, ToolCallState.RUNNING)), false))
        assertTrue(running.structureChanged)
        assertTrue(running.streamingIds.isEmpty())
        val card = messages.last() as ChatMessage.ToolCall
        assertEquals(103L, card.id)
        assertTrue(card.isRunning)
        assertNull(card.result)

        val done = messages.draw(renderer, RunSnapshot("c", listOf(prompt, said, call(3, ToolCallState.FINISHED, "5 results")), false))
        assertTrue(done.structureChanged)
        val finished = messages.last() as ChatMessage.ToolCall
        assertEquals(103L, finished.id)
        assertEquals("c3", finished.callId)
        assertEquals("web_search", finished.name)
        assertFalse(finished.isRunning)
        assertEquals("5 results", finished.result)
        assertEquals(6, messages.size)
    }

    @Test
    fun anAbortedTurnWithoutWordsIsNotDrawnAndTheOthersSayTheyStopped() {
        val renderer = AgentRunRenderer(labels)
        val messages = ArrayList(saved)
        val prompt = RunItem.Prompt(1, userMessage("go"), queued = false)
        val partial = reply(2, "Half", false, StopReason.ABORTED)
        val empty = reply(3, "", false, StopReason.ABORTED)
        val tool = call(4, ToolCallState.FINISHED, "Operation aborted", error = true)

        // The stop lands while the screen is drawing the run.
        messages.draw(renderer, RunSnapshot("c", listOf(prompt, reply(2, "Hal", true), call(4, ToolCallState.RUNNING)), finished = false))
        val change = messages.draw(renderer, RunSnapshot("c", listOf(prompt, partial, tool, empty), finished = true))

        assertTrue(change.structureChanged)
        assertTrue(change.finished)
        assertNull(change.failure)
        assertEquals(listOf("earlier", "go"), messages.userTexts())
        val bubble = messages[4] as ChatMessage.AiMessage
        assertEquals("Half", bubble.text)
        assertEquals("Stopped", bubble.status)
        assertFalse(bubble.isGenerating)
        val card = messages.last() as ChatMessage.ToolCall
        assertTrue(card.isError)
        assertEquals("Operation aborted", card.result)
        assertEquals(6, messages.size)
    }

    @Test
    fun aFinishedRunNeverDrawnHereIsLeftAsSaved() {
        val renderer = AgentRunRenderer(labels)
        val messages = ArrayList(saved)
        messages += ChatMessage.UserMessage(3, "go")
        messages += ChatMessage.AiMessage(4, "Done.")

        val change = messages.draw(
            renderer,
            RunSnapshot("c", listOf(RunItem.Prompt(1, userMessage("go"), false), reply(2, "Done.", false)), finished = true),
        )

        assertFalse(change.structureChanged)
        assertFalse(change.finished)
        assertTrue(change.streamingIds.isEmpty())
        assertEquals(5, messages.size)
        assertEquals(4L, messages.last().id)
    }

    @Test
    fun aScreenRebuiltMidRunReplacesTheSavedCopyInsteadOfDoublingIt() {
        val renderer = AgentRunRenderer(labels)
        // What the previous screen saved before it went away.
        val messages = ArrayList(saved)
        messages += ChatMessage.UserMessage(3, "go")
        messages += ChatMessage.AiMessage(4, "Look")
        messages += ChatMessage.ToolCall(5, "c3", "web_search", """{"query":"q"}""", isRunning = true)
        val prompt = RunItem.Prompt(1, userMessage("go"), queued = false)

        val change = messages.draw(
            renderer,
            RunSnapshot("c", listOf(prompt, reply(2, "Looking.", false), call(3, ToolCallState.RUNNING)), finished = false),
            promptAlreadyListed = true,
        )

        assertTrue(change.structureChanged)
        assertEquals(listOf("earlier", "go"), messages.userTexts())
        assertEquals(6, messages.size)
        assertEquals("Looking.", (messages[4] as ChatMessage.AiMessage).text)
        assertTrue((messages[5] as ChatMessage.ToolCall).isRunning)

        // The next snapshot continues in place.
        val next = messages.draw(
            renderer,
            RunSnapshot("c", listOf(prompt, reply(2, "Looking.", false), call(3, ToolCallState.FINISHED, "ok")), finished = false),
            promptAlreadyListed = true,
        )
        assertTrue(next.structureChanged)
        assertEquals(6, messages.size)
        assertEquals("ok", (messages[5] as ChatMessage.ToolCall).result)
    }

    @Test
    fun theSameWordsSentEarlierAreNotTakenForTheRunsPrompt() {
        val renderer = AgentRunRenderer(labels)
        val messages = ArrayList(saved)
        messages += ChatMessage.UserMessage(3, "go")
        messages += ChatMessage.AiMessage(4, "an earlier answer")
        messages += ChatMessage.UserMessage(5, "go")
        messages += ChatMessage.AiMessage(6, "another answer")
        messages += ChatMessage.UserMessage(7, "later")
        val prompt = RunItem.Prompt(1, userMessage("go"), queued = false)

        // Only an answer tail may be replaced; a user turn after the prompt says it is history.
        messages.draw(renderer, RunSnapshot("c", listOf(prompt, reply(2, "new", false)), finished = false), promptAlreadyListed = true)

        assertEquals(listOf("earlier", "go", "go", "later", "go"), messages.userTexts())
        assertEquals("another answer", (messages[6] as ChatMessage.AiMessage).text)
    }

    @Test
    fun aPromptSteeredInWhileTheRunWentOnIsPartOfTheSavedRunNotTheStartOfAnother() {
        val renderer = AgentRunRenderer(labels)
        // Saved while the first turn was being written, with a second prompt waiting behind it.
        val messages = ArrayList(saved)
        messages += ChatMessage.UserMessage(3, "go")
        messages += ChatMessage.AiMessage(4, "Look")
        messages += ChatMessage.UserMessage(5, "and then some")
        val prompt = RunItem.Prompt(1, userMessage("go"), queued = false)
        val steered = RunItem.Prompt(2, userMessage("and then some"), queued = false)

        messages.draw(
            renderer,
            RunSnapshot("c", listOf(prompt, reply(3, "Looking. All of it.", false), steered), finished = false),
            promptAlreadyListed = true,
        )

        assertEquals(listOf("earlier", "go", "and then some"), messages.userTexts())
        assertEquals(6, messages.size)
        // What was saved keeps its place and its number.
        assertEquals(3L, (messages[3] as ChatMessage.UserMessage).id)
        assertEquals(4L, (messages[4] as ChatMessage.AiMessage).id)
        assertEquals("Looking. All of it.", (messages[4] as ChatMessage.AiMessage).text)
        assertEquals(5L, (messages[5] as ChatMessage.UserMessage).id)

        // The same words twice: the run's prompt and its steered twin are one run of two, not three.
        val twice = ArrayList(saved)
        twice += ChatMessage.UserMessage(3, "go")
        twice += ChatMessage.UserMessage(4, "go")
        twice.draw(
            AgentRunRenderer(labels),
            RunSnapshot("c", listOf(prompt, RunItem.Prompt(2, userMessage("go"), queued = false)), finished = true),
            promptAlreadyListed = true,
            endedUnseen = true,
        )
        assertEquals(listOf("earlier", "go", "go"), twice.userTexts())
        assertEquals(5, twice.size)
    }

    @Test
    fun theEmptyBubbleOfAnAbortedTurnDoesNotHideThePromptsSavedBesideIt() {
        // The run was stopped while a second prompt waited: saved as the two prompts around the bubble of the turn that never spoke.
        val messages = ArrayList(saved)
        messages += ChatMessage.UserMessage(3, "go")
        messages += ChatMessage.AiMessage(4, "")
        messages += ChatMessage.UserMessage(5, "go on")
        val items = listOf(RunItem.Prompt(1, userMessage("go"), queued = false), RunItem.Prompt(2, userMessage("go on"), queued = false))

        val change = messages.draw(AgentRunRenderer(labels), RunSnapshot("c", items, finished = true), promptAlreadyListed = true, endedUnseen = true)

        assertTrue(change.structureChanged)
        assertEquals(listOf("earlier", "go", "go on"), messages.userTexts())
        assertEquals(5, messages.size)
        assertEquals(5L, (messages[4] as ChatMessage.UserMessage).id)
    }

    @Test
    fun anEarlierExchangeIsNotTakenForTheRunEvenWhenItsWordsLineUp() {
        val renderer = AgentRunRenderer(labels)
        // Asked and answered before; asked again, and steered with the same words while the run went on.
        val messages = ArrayList(saved)
        messages += ChatMessage.UserMessage(3, "go")
        messages += ChatMessage.AiMessage(4, "an earlier answer")
        messages += ChatMessage.UserMessage(5, "go")
        messages += ChatMessage.UserMessage(6, "go")
        val prompt = RunItem.Prompt(1, userMessage("go"), queued = false)

        messages.draw(
            renderer,
            RunSnapshot("c", listOf(prompt, RunItem.Prompt(2, userMessage("go"), queued = false)), finished = false),
            promptAlreadyListed = true,
        )

        assertEquals(listOf("earlier", "go", "go", "go"), messages.userTexts())
        assertEquals("an earlier answer", (messages[4] as ChatMessage.AiMessage).text)
    }

    @Test
    fun afterAResetTheNextRunIsAddedNotDrawnOverTheLastOne() {
        val renderer = AgentRunRenderer(labels)
        val messages = ArrayList(saved)
        val prompt = RunItem.Prompt(1, userMessage("go"), queued = false)
        messages.draw(renderer, RunSnapshot("c", listOf(prompt, reply(2, "first", true)), finished = false))
        messages.draw(renderer, RunSnapshot("c", listOf(prompt, reply(2, "first", false)), finished = true))
        assertEquals(5, messages.size)

        // A finished run the renderer has not seen is none of its business.
        renderer.reset()
        messages.draw(renderer, RunSnapshot("c", listOf(prompt, reply(2, "first", false)), finished = true))
        assertEquals(5, messages.size)

        val next = RunItem.Prompt(1, userMessage("again"), queued = false)
        messages.draw(renderer, RunSnapshot("d", listOf(next, reply(2, "second", true)), finished = false))
        messages.draw(renderer, RunSnapshot("d", listOf(next, reply(2, "second", false)), finished = true))

        assertEquals(7, messages.size)
        assertEquals(listOf("earlier", "go", "again"), messages.userTexts())
        assertEquals("first", (messages[4] as ChatMessage.AiMessage).text)
        assertEquals("second", (messages[6] as ChatMessage.AiMessage).text)
    }

    @Test
    fun aRunThatEndedWhileNoScreenWasWatchingIsDrawnAsItEnded() {
        val renderer = AgentRunRenderer(labels)
        // What the screen saved before it went away: the prompt and half a reply.
        val messages = ArrayList(saved)
        messages += ChatMessage.UserMessage(3, "go")
        messages += ChatMessage.AiMessage(4, "Half a re")
        val prompt = RunItem.Prompt(1, userMessage("go"), queued = false)
        val end = RunSnapshot(
            "c",
            listOf(prompt, reply(2, "All of it.", false, StopReason.ABORTED), call(3, ToolCallState.FINISHED, "ok")),
            finished = true,
        )

        val change = messages.draw(renderer, end, promptAlreadyListed = true, endedUnseen = true)

        assertTrue(change.structureChanged)
        assertTrue(change.finished)
        assertEquals(6, messages.size)
        assertEquals(listOf("earlier", "go"), messages.userTexts())
        val reply = messages[4] as ChatMessage.AiMessage
        assertEquals("All of it.", reply.text)
        assertEquals("Stopped", reply.status)
        assertFalse(reply.isGenerating)
        assertEquals("ok", (messages[5] as ChatMessage.ToolCall).result)

        // Nothing of the run was ever saved: the prompt comes along with it.
        val bare = ArrayList(saved)
        AgentRunRenderer(labels).render(bare, end, true, { nextId++ }, endedUnseen = true)

        assertEquals(listOf("earlier", "go"), bare.userTexts())
        assertEquals(6, bare.size)
    }

    @Test
    fun whileTheRunGoesOnOnlyItsLatestReplyLooksStillWritten() {
        val renderer = AgentRunRenderer(labels)
        val messages = mutableListOf<ChatMessage>()
        val prompt = RunItem.Prompt(1, userMessage("go"), queued = false)
        val first = reply(2, "Looking.", false)

        // The model's words are complete and a tool is running: the reply keeps its Stop button.
        messages.draw(renderer, RunSnapshot("c", listOf(prompt, first, call(3, ToolCallState.RUNNING)), finished = false))
        assertTrue((messages[1] as ChatMessage.AiMessage).isGenerating)
        assertEquals(listOf<Long>(), messages.draw(renderer, RunSnapshot("c", listOf(prompt, first, call(3, ToolCallState.RUNNING)), finished = false)).streamingIds)

        messages.draw(
            renderer,
            RunSnapshot("c", listOf(prompt, first, call(3, ToolCallState.FINISHED, "ok"), reply(4, "Found it.", true)), finished = false),
        )
        assertFalse((messages[1] as ChatMessage.AiMessage).isGenerating)
        assertTrue((messages[3] as ChatMessage.AiMessage).isGenerating)

        messages.draw(
            renderer,
            RunSnapshot("c", listOf(prompt, first, call(3, ToolCallState.FINISHED, "ok"), reply(4, "Found it.", false)), finished = true),
        )
        assertFalse(messages.filterIsInstance<ChatMessage.AiMessage>().any { it.isGenerating })
    }

    @Test
    fun thinkingIsShownInTheStreamsOwnFormatAndFailuresGetAStatus() {
        val renderer = AgentRunRenderer(labels)
        val messages = mutableListOf<ChatMessage>()
        val prompt = RunItem.Prompt(1, userMessage("go"), queued = true)
        val thinking = RunItem.Reply(2, AgentMessage.Assistant(listOf(ContentBlock.Thinking("hmm"))), streaming = true)

        messages.draw(renderer, RunSnapshot("c", listOf(prompt, thinking), finished = false))

        assertTrue((messages[0] as ChatMessage.UserMessage).isPrefilling)
        assertEquals("<think>\nhmm", (messages[1] as ChatMessage.AiMessage).text)

        val both = RunItem.Reply(2, AgentMessage.Assistant(listOf(ContentBlock.Thinking("hmm"), ContentBlock.Text("A"))), true)
        messages.draw(renderer, RunSnapshot("c", listOf(prompt.copy(queued = false), both), finished = false))
        assertFalse((messages[0] as ChatMessage.UserMessage).isPrefilling)
        assertEquals("<think>\nhmm\n</think>\nA", (messages[1] as ChatMessage.AiMessage).text)

        val failed = RunItem.Reply(
            2,
            AgentMessage.Assistant(stopReason = StopReason.ERROR, errorMessage = "engine gone"),
            streaming = false,
        )
        val last = messages.draw(renderer, RunSnapshot("c", listOf(prompt.copy(queued = false), failed), true, failure = "engine gone"))

        assertTrue(last.finished)
        assertEquals("engine gone", last.failure)
        assertEquals("engine gone", (messages[1] as ChatMessage.AiMessage).status)
    }

    @Test
    fun aPanelIsDrawnWithItsCard() {
        val messages = ArrayList(saved)
        val panel = UiPanel("Rain", "<p>Rain</p>")
        val shown = RunItem.ToolCall(
            3,
            "c3",
            "render_ui",
            "{}",
            ToolCallState.FINISHED,
            "The panel \"Rain\" is shown to the user in the chat.",
            false,
            panel,
        )

        messages.draw(renderer = AgentRunRenderer(labels), snapshot = RunSnapshot("c", listOf(shown), finished = true), endedUnseen = true)

        val card = messages.last() as ChatMessage.ToolCall
        assertEquals("render_ui", card.name)
        assertEquals(panel, card.ui)
    }
}

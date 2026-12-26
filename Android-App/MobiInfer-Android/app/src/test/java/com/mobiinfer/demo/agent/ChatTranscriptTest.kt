package com.mobiinfer.demo.agent

import com.mobiinfer.demo.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatTranscriptTest {

    private fun turn(vararg messages: ChatMessage) = ChatTranscript.toAgentMessages(messages.toList())

    private fun user(text: String) = ChatMessage.UserMessage(0, text)
    private fun said(text: String) = ChatMessage.AiMessage(0, text)

    private fun card(
        callId: String,
        name: String,
        arguments: String = "{}",
        result: String? = "ok",
        error: Boolean = false,
        running: Boolean = false,
    ) = ChatMessage.ToolCall(0, callId, name, arguments, isRunning = running, isError = error, result = result)

    @Test
    fun plainTurnsKeepTheirOrderAndLoseOnlySurroundingSpace() {
        val agent = turn(ChatMessage.WelcomeCard(), user("  Hi there "), said("Hello!"), user("More"), said("Sure."))

        assertEquals(4, agent.size)
        assertEquals(listOf("user", "assistant", "user", "assistant"), agent.map { it.role })
        assertEquals("Hi there", (agent[0] as AgentMessage.User).text)
        assertEquals("Hello!", (agent[1] as AgentMessage.Assistant).text)
        assertEquals(StopReason.STOP, (agent[3] as AgentMessage.Assistant).stopReason)
        assertTrue((agent[3] as AgentMessage.Assistant).toolCalls.isEmpty())
    }

    @Test
    fun toolCardsReformTheCallsAndResultsOfAnEarlierRun() {
        val agent = turn(
            user("Weather in Osaka?"),
            said("Let me look that up."),
            card("c1", "web_search", """{"query":"Osaka weather"}""", result = "5 results"),
            card("c2", "fetch_url", """{"url":"https://example.com/a"}""", result = "HTTP 404", error = true),
            said("It is raining."),
        )

        assertEquals(listOf("user", "assistant", "toolResult", "toolResult", "assistant"), agent.map { it.role })
        val calling = agent[1] as AgentMessage.Assistant
        assertEquals("Let me look that up.", calling.text)
        assertEquals(StopReason.TOOL_USE, calling.stopReason)
        assertEquals(
            listOf(ContentBlock.ToolCall("c1", "web_search", """{"query":"Osaka weather"}"""), ContentBlock.ToolCall("c2", "fetch_url", """{"url":"https://example.com/a"}""")),
            calling.toolCalls,
        )
        val first = agent[2] as AgentMessage.ToolResult
        assertEquals("c1", first.toolCallId)
        assertEquals("web_search", first.toolName)
        assertEquals("5 results", first.text)
        assertFalse(first.isError)
        val second = agent[3] as AgentMessage.ToolResult
        assertEquals("c2", second.toolCallId)
        assertEquals("fetch_url", second.toolName)
        assertEquals("HTTP 404", second.text)
        assertTrue(second.isError)
        val answer = agent[4] as AgentMessage.Assistant
        assertEquals("It is raining.", answer.text)
        assertEquals(StopReason.STOP, answer.stopReason)
    }

    @Test
    fun aCallWithNoWordsBeforeItStillGetsItsAssistantTurn() {
        val agent = turn(user("17 * 23?"), card("c1", "calculator", """{"expression":"17 * 23"}""", result = "391"), said("391."))

        assertEquals(listOf("user", "assistant", "toolResult", "assistant"), agent.map { it.role })
        val calling = agent[1] as AgentMessage.Assistant
        assertEquals("", calling.text)
        assertEquals(StopReason.TOOL_USE, calling.stopReason)
        assertEquals(listOf(ContentBlock.ToolCall("c1", "calculator", """{"expression":"17 * 23"}""")), calling.toolCalls)
        assertEquals("391", (agent[2] as AgentMessage.ToolResult).text)
        assertEquals("391.", (agent[3] as AgentMessage.Assistant).text)
    }

    @Test
    fun aCallThatNeverFinishedIsShownWithoutAResult() {
        val agent = turn(user("go"), card("c1", "calculator", result = null, running = true))

        assertEquals(listOf("user", "assistant", "toolResult"), agent.map { it.role })
        assertEquals(listOf(ContentBlock.ToolCall("c1", "calculator", "{}")), (agent[1] as AgentMessage.Assistant).toolCalls)
        assertEquals("(no result)", (agent[2] as AgentMessage.ToolResult).text)
    }

    @Test
    fun aTurnLeftOutOfTheHistoryTakesItsAnswerAndToolCardsWithIt() {
        val agent = turn(
            user("first"),
            said("kept"),
            ChatMessage.UserMessage(0, "too long", excludeFromHistory = true),
            said("an answer to nothing"),
            card("c1", "calculator", result = "1"),
            said("still not shown"),
            user("second"),
            said("also kept"),
        )

        assertEquals(listOf("user", "assistant", "user", "assistant"), agent.map { it.role })
        assertEquals(listOf("first", "kept", "second", "also kept"), agent.map { (it as? AgentMessage.User)?.text ?: (it as AgentMessage.Assistant).text })
    }

    @Test
    fun aPictureOnlyTurnIsLeftOutTogetherWithItsAnswer() {
        val agent = turn(user(""), said("A cat on a sofa."), user("What breed?"), said("Looks like a tabby."))

        assertEquals(listOf("user", "assistant"), agent.map { it.role })
        assertEquals("What breed?", (agent[0] as AgentMessage.User).text)
        assertEquals("Looks like a tabby.", (agent[1] as AgentMessage.Assistant).text)
    }

    @Test
    fun reasoningPlaceholdersAndCardsNeverReachTheModel() {
        val agent = turn(
            ChatMessage.WelcomeCard(),
            ChatMessage.ModelDownloadPrompt(1, "qwen"),
            user("question"),
            ChatMessage.AiMessage(2, "Thinking…", isLoadingPlaceholder = true),
            ChatMessage.AiMessage(3, "<think>\nweighing options\n</think>\nVisible answer."),
            ChatMessage.ImageResult(4, "a cat", null, null),
            ChatMessage.AiMessage(5, "", isGenerating = true),
        )

        assertEquals(listOf("user", "assistant"), agent.map { it.role })
        assertEquals("question", (agent[0] as AgentMessage.User).text)
        assertEquals("Visible answer.", (agent[1] as AgentMessage.Assistant).text)
    }

    @Test
    fun aListWithNothingToSayStaysEmpty() {
        assertTrue(turn(ChatMessage.WelcomeCard(), ChatMessage.ModelDownloadPrompt(1, "qwen")).isEmpty())
        assertTrue(turn().isEmpty())
    }
}

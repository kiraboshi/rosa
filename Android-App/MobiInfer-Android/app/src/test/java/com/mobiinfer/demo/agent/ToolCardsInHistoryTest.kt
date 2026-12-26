package com.mobiinfer.demo.agent

import com.mobiinfer.demo.ChatMessage
import com.mobiinfer.demo.ConversationStore
import org.junit.Assert.assertEquals
import org.junit.Test

/** How the cards of an agent run read when the chat is replayed into plain chat. */
class ToolCardsInHistoryTest {

    private fun user(text: String, excluded: Boolean = false) = ChatMessage.UserMessage(0, text, excludeFromHistory = excluded)
    private fun said(text: String) = ChatMessage.AiMessage(0, text)
    private fun card(name: String, arguments: String = "{}", result: String? = "ok", error: Boolean = false) =
        ChatMessage.ToolCall(0, "c-$name", name, arguments, isError = error, result = result)

    @Test
    fun toolLinesJoinTheAssistantsTurnTogetherWithTheAnswerThatFollows() {
        val turns = ConversationStore.toHistoryTurns(
            listOf(
                user("Weather in Osaka?"),
                said("Let me look that up."),
                card("web_search", """{"query":"Osaka weather"}""", result = "5 results"),
                card("fetch_url", """{"url":"https://example.com/a"}""", result = "HTTP 404", error = true),
                said("It is raining."),
            )
        )

        assertEquals(listOf("user", "assistant"), turns.map { it.role })
        assertEquals(
            "Let me look that up.\n\n[web_search(query: Osaka weather) -> 9 characters]\n\n" +
                "[fetch_url(url: https://example.com/a) -> failed: HTTP 404]\n\nIt is raining.",
            turns[1].text,
        )
    }

    @Test
    fun aCallThatNeverFinishedIsReplayedAsSuch() {
        val turns = ConversationStore.toHistoryTurns(listOf(user("go"), said(""), card("calculator", """{"expression":"1+1"}""", result = null), said("...")))

        // An empty bubble is no assistant turn, so the card has nothing to join.
        assertEquals(listOf("user", "assistant"), turns.map { it.role })
        assertEquals("...", turns[1].text)
    }

    @Test
    fun aCardWithNoAssistantTurnAboveItIsDroppedWithoutJoiningTurns() {
        val turns = ConversationStore.toHistoryTurns(
            listOf(user("go"), card("calculator", result = "1"), said("Done."), user("next"), card("calculator"), user("and"))
        )

        assertEquals(listOf("user", "assistant", "user", "user"), turns.map { it.role })
        assertEquals(listOf("go", "Done.", "next", "and"), turns.map { it.text })
    }

    @Test
    fun theCardsOfAnExcludedTurnAreNotAttachedToTheTurnBeforeIt() {
        val turns = ConversationStore.toHistoryTurns(
            listOf(user("q1"), said("a1"), user("too long", excluded = true), said("partial"), card("calculator"), user("q2"), said("a2"))
        )

        assertEquals(listOf("user", "assistant", "user", "assistant"), turns.map { it.role })
        assertEquals(listOf("q1", "a1", "q2", "a2"), turns.map { it.text })
    }
}

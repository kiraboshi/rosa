package com.mobiinfer.demo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Three chats of the first evening were called "Hi"; the next thing said tells more. */
class ChatTitlesTest {

    @Test
    fun aGreetingIsPassedOverForWhatTheChatIsAbout() {
        assertEquals("What about now", ChatTitles.pick(listOf("Hi", "What about now", "What tools do you have")))
        assertEquals("read my latest text messages", ChatTitles.pick(listOf("Can you read my latest text messages")))
        assertEquals("check your system environment and tell me about it", ChatTitles.pick(listOf("Hi can you check your system environment and tell me about it")))
        assertEquals("draw me a generated panel example", ChatTitles.pick(listOf("hi can you draw me a generated panel example")))
        assertEquals("Show me a ux panel", ChatTitles.pick(listOf("Show me a ux panel")))
        assertEquals("update your own system prompt", ChatTitles.pick(listOf("Can you update your own system prompt")))
        // Greetings, and marks that are not words, say nothing.
        assertNull(ChatTitles.pick(listOf("Hi", "Okay.", "  ?  ", "")))
    }

    @Test
    fun oneLineIsTakenAndWordsOfTheRequestComeOff() {
        assertEquals("read the file?", ChatTitles.clean("Please can you\nread the file?"))
        assertEquals("wow", ChatTitles.clean("wow"))
        assertEquals("", ChatTitles.clean("Can you?"))
        // A quotation stays as typed: a name that starts lowercase is not "corrected", nor is a question mark dropped.
        assertEquals("check iPhone battery life", ChatTitles.clean("can you check iPhone battery life"))
        assertEquals("tell me: Weather in Osaka?", ChatTitles.clean("Could you tell me: Weather in Osaka?"))
    }

    @Test
    fun aGreetingTitleGivesWayOnceTheChatHasASubjectAndNothingElseMoves() {
        fun said(vararg texts: String) = texts.mapIndexed { index, text -> ChatMessage.UserMessage(index + 1L, text) }
        val hi = ConversationMeta("c1", "Hi", 0L, 0L, ConversationTitleSource.AUTO)

        assertEquals("What tools do you have" to ConversationTitleSource.AUTO, ConversationStore.resolveTitleOnSave(hi, said("Hi", "What tools do you have")))
        // Still only a greeting: the title stays as it was.
        assertEquals("Hi" to ConversationTitleSource.AUTO, ConversationStore.resolveTitleOnSave(hi, said("Hi", "ok")))
        // A title that says something, or one the user wrote, is kept.
        val own = ConversationMeta("c2", "KV cache costs", 0L, 0L, ConversationTitleSource.AUTO)
        assertEquals("KV cache costs" to ConversationTitleSource.AUTO, ConversationStore.resolveTitleOnSave(own, said("KV cache costs", "and S3")))
        val custom = ConversationMeta("c3", "Mine", 0L, 0L, ConversationTitleSource.CUSTOM)
        assertEquals("Mine" to ConversationTitleSource.CUSTOM, ConversationStore.resolveTitleOnSave(custom, said("Hi", "anything")))
    }

    @Test
    fun theStoreTitlesAChatFromWhatWasSaidInIt() {
        fun said(vararg texts: String) = texts.mapIndexed { index, text -> ChatMessage.UserMessage(index + 1L, text) }
        // The first thing that says something, cut like any title when it is long.
        assertEquals("read my latest text mess…", ConversationStore.autoTitle(said("Hi", "Can you read my latest text messages")))
        assertEquals("read my SMS", ConversationStore.autoTitle(said("Hi", "Can you read my SMS")))
        assertNull(ConversationStore.autoTitle(said("Hi")))
        assertNull(ConversationStore.autoTitle(emptyList()))
        assertTrue(ConversationStore.autoTitle(said("Can you read my latest text messages and a good deal more than twenty-four characters"))!!.endsWith("…"))
    }
}

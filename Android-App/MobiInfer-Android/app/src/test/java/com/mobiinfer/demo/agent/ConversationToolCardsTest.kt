package com.mobiinfer.demo.agent

import android.content.ContextWrapper
import com.mobiinfer.demo.ChatMessage
import com.mobiinfer.demo.ConversationStore
import com.mobiinfer.demo.agent.ui.UiPanel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** A conversation that holds agent tool cards, saved to disk and read back. */
class ConversationToolCardsTest {

    /** The store asks the context only for its files directory. */
    private class FilesDirContext(private val dir: File) : ContextWrapper(null) {
        override fun getFilesDir(): File = dir
    }

    @get:Rule
    val tempFolder = TemporaryFolder()

    // The parsed index lives for the process, and another test may have filled it.
    @Before
    @After
    fun forgetIndex() = ConversationStore.invalidateIndexCacheForTest()

    private fun context() = FilesDirContext(tempFolder.root)

    @Test
    fun toolCardsSurviveASaveAndLoad() {
        val context = context()
        val messages = listOf(
            ChatMessage.UserMessage(1, "Weather in Osaka?"),
            ChatMessage.AiMessage(2, "Let me look that up."),
            ChatMessage.ToolCall(3, "c1", "web_search", """{"query":"Osaka weather"}""", result = "5 results"),
            ChatMessage.ToolCall(4, "c2", "fetch_url", """{"url":"https://example.com/a?q=1"}""", isError = true, result = "HTTP 404"),
            ChatMessage.AiMessage(5, "It is raining.", status = "2.3 s"),
        )

        ConversationStore.save(context, "conv-1", messages)

        assertEquals(messages, ConversationStore.load(context, "conv-1"))
        val listed = ConversationStore.list(context).single()
        assertEquals("conv-1", listed.id)
        assertEquals("Weather in Osaka?", listed.title)
    }

    @Test
    fun aCallStillRunningIsSavedWithoutAResult() {
        val context = context()
        val running = ChatMessage.ToolCall(2, "c1", "calculator", """{"expression":"17 * 23"}""", isRunning = true)

        ConversationStore.save(context, "conv-1", listOf(ChatMessage.UserMessage(1, "17 * 23?"), running))

        // Back as a card that says the call never finished.
        assertEquals(
            ChatMessage.ToolCall(2, "c1", "calculator", """{"expression":"17 * 23"}"""),
            ConversationStore.load(context, "conv-1").last(),
        )
    }

    @Test
    fun whichModelAnsweredIsSavedWithTheReply() {
        val context = context()
        val messages = listOf(
            ChatMessage.UserMessage(1, "Hello"),
            ChatMessage.AiMessage(2, "Hi from DeepSeek.", model = "deepseek-flash"),
            ChatMessage.AiMessage(3, "From the phone, then.", status = "The online model could not be reached; answered on the phone."),
        )

        ConversationStore.save(context, "conv-1", messages)

        val loaded = ConversationStore.load(context, "conv-1")
        assertEquals(messages, loaded)
        // A reply the phone gave has no model of its own named, not an empty one.
        assertNull((loaded[2] as ChatMessage.AiMessage).model)
    }

    @Test
    fun aConversationWithoutCardsLoadsAsBefore() {
        val context = context()
        val messages = listOf(
            ChatMessage.UserMessage(1, "Hello"),
            ChatMessage.AiMessage(2, "Hi there!"),
            ChatMessage.WelcomeCard(),
            ChatMessage.AiMessage(3, "Loading…", isLoadingPlaceholder = true),
        )

        ConversationStore.save(context, "conv-1", messages)

        // UI-only cards and the loading placeholder are not kept.
        assertEquals(messages.take(2), ConversationStore.load(context, "conv-1"))
    }

    @Test
    fun aThreadNothingWasEverSaidInIsToldFromADamagedOne() {
        val context = context()
        val thread = ConversationStore.newDraftId()

        // Never saved: no file at all.
        assertTrue(ConversationStore.isUnwritten(context, thread))
        assertNull(ConversationStore.loadOrNull(context, thread))

        // The agent's record alone beside it, with no messages: still nothing said.
        ConversationStore.agentTranscriptFile(context, thread)!!.writeText("{}\n")
        assertTrue(ConversationStore.isUnwritten(context, thread))

        ConversationStore.save(context, thread, listOf(ChatMessage.UserMessage(1, "Hello")))

        assertFalse(ConversationStore.isUnwritten(context, thread))
    }

    @Test
    fun deletingAConversationRemovesItsAgentRecordToo() {
        // Rewriting the index renames over an existing file, which Windows refuses.
        Assume.assumeFalse(System.getProperty("os.name", "").startsWith("Windows"))
        val context = context()
        ConversationStore.save(context, "conv-1", listOf(ChatMessage.UserMessage(1, "Hello"), ChatMessage.AiMessage(2, "Hi")))
        val record = ConversationStore.agentTranscriptFile(context, "conv-1")!!
        record.writeText("{}\n")
        assertTrue(record.isFile)

        ConversationStore.delete(context, "conv-1")

        assertFalse(record.exists())
        assertFalse(record.parentFile!!.exists())
        assertTrue(ConversationStore.list(context).isEmpty())
    }

    @Test
    fun theAgentRecordLivesBesideTheMessagesAndOnlyForAValidId() {
        val context = context()

        val file = ConversationStore.agentTranscriptFile(context, "conv-1")!!

        assertEquals("agent.jsonl", file.name)
        assertEquals(File(context.filesDir, "conversations/conv-1"), file.parentFile)
        assertNull(ConversationStore.agentTranscriptFile(context, null))
        assertNull(ConversationStore.agentTranscriptFile(context, "../shared_prefs"))
    }

    @Test
    fun aPanelShownByACallIsSavedWithIt() {
        val context = context()
        val panel = UiPanel("Rain by month", "<p>Rain</p>")
        val messages = listOf(
            ChatMessage.UserMessage(1, "Chart it"),
            ChatMessage.ToolCall(
                2,
                "c1",
                "render_ui",
                """{"title":"Rain by month","html":"<p>Rain</p>"}""",
                result = "The panel \"Rain by month\" is shown to the user in the chat.",
                ui = panel,
            ),
            ChatMessage.ToolCall(3, "c2", "calculator", """{"expression":"1+1"}""", result = "2"),
        )

        ConversationStore.save(context, "conv-panel", messages)

        val loaded = ConversationStore.load(context, "conv-panel")
        assertEquals(panel, (loaded[1] as ChatMessage.ToolCall).ui)
        assertNull((loaded[2] as ChatMessage.ToolCall).ui)
        assertNull((loaded[1] as ChatMessage.ToolCall).ui!!.replaces)
    }

    @Test
    fun aPanelThatTookThePlaceOfAnotherIsSavedWithThat() {
        val context = context()
        val messages = listOf(
            ChatMessage.UserMessage(1, "Chart it"),
            ChatMessage.ToolCall(2, "c1", "render_ui", "{}", result = "shown", ui = UiPanel("Rain", "<p>Rain</p>")),
            ChatMessage.ToolCall(3, "c2", "render_ui", "{}", result = "replaced", ui = UiPanel("Rain", "<p>More rain</p>", "c1")),
        )

        ConversationStore.save(context, "conv-replaced", messages)

        val loaded = ConversationStore.load(context, "conv-replaced")
        assertEquals(UiPanel("Rain", "<p>More rain</p>", "c1"), (loaded[2] as ChatMessage.ToolCall).ui)
    }
}

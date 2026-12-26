package com.mobiinfer.demo.agent.ui

import com.mobiinfer.demo.agent.AgentLlmClient
import com.mobiinfer.demo.agent.AgentLlmRequest
import com.mobiinfer.demo.agent.AgentMessage
import com.mobiinfer.demo.agent.AssistantDelta
import com.mobiinfer.demo.agent.ContentBlock
import com.mobiinfer.demo.agent.StopReason
import com.mobiinfer.demo.agent.extend.BuiltinSkills
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** The online model writing a panel's page from what the panel should show. */
class PanelWriterTest {

    /** The model: what it was asked, and what it answers. */
    private class Model(var answer: () -> AgentMessage.Assistant) : AgentLlmClient {
        var requests = 0
        var failure: Exception? = null
        lateinit var system: String
        lateinit var user: String
        var tools = -1

        override suspend fun stream(
            request: AgentLlmRequest,
            onDelta: suspend (AssistantDelta, AgentMessage.Assistant) -> Unit,
        ): AgentMessage.Assistant {
            requests++
            system = request.systemPrompt
            user = (request.messages.single() as AgentMessage.User).text
            tools = request.tools.size
            failure?.let { throw it }
            return answer()
        }
    }

    private fun said(text: String) = AgentMessage.Assistant(listOf(ContentBlock.Text(text)))

    @Test
    fun theModelIsAskedForThePageAloneWithTheSkillAsItsGuide() = runBlocking {
        val model = Model { said("```html\n<div class=\"card\">Rain</div>\n```") }

        val page = PanelWriter(model).write("Rain by month", "Bars for each month's rainfall.")

        assertEquals("<div class=\"card\">Rain</div>", page)
        assertEquals(1, model.requests)
        // No tools of the agent's, the skill as the guide, and the spec as the user's words.
        assertEquals(0, model.tools)
        assertTrue(model.system.startsWith("You write one page of HTML for a panel"))
        assertTrue(model.system.endsWith(BuiltinSkills.BUILDING_PANELS.body))
        assertEquals("Title: Rain by month\n\nThe panel should show:\nBars for each month's rainfall.", model.user)
    }

    @Test
    fun proseAroundThePageIsDroppedAndOnlyAPageWillDo() {
        assertEquals("<p>one</p>", PanelWriter.page("Here you go:\n<p>one</p>\nHope it helps."))
        assertEquals("<p>x</p>", PanelWriter.page("  <p>x</p>  "))
        assertEquals("<!DOCTYPE html><html><body><p>x</p></body></html>", PanelWriter.page("<!DOCTYPE html><html><body><p>x</p></body></html>"))
        assertEquals("<div>a</div>", PanelWriter.page("Some words that are not a page.\n\n```\n<div>a</div>\n```"))
        // The second fence is not looked at: the first page is the page.
        assertEquals("<b>1</b>", PanelWriter.page("```\n<b>1</b>\n```\nand another:\n```\n<b>2</b>\n```"))
        for (nothing in listOf("", "   ", "I cannot write that.", "2 < 3 and 4 > 1")) {
            assertEquals(nothing, null, PanelWriter.page(nothing))
        }
        // More than a panel may hold is not held.
        assertEquals(null, PanelWriter.page("<p>" + "x".repeat(UiPanel.MAX_HTML) + "</p>"))
    }

    @Test
    fun aFailureIsSaidWithItsReasonAndACancellationPasses() {
            runBlocking {
            val model = Model { said("unused") }
            val writer = PanelWriter(model)

            model.answer = { AgentMessage.Assistant(listOf(ContentBlock.Text("")), stopReason = StopReason.ERROR, errorMessage = "HTTP 500: the server is busy") }
            val failed = assertThrows(IllegalStateException::class.java) { runBlocking { writer.write("A", "One.") } }
            assertEquals("The online model could not write the page: HTTP 500: the server is busy.", failed.message)

            model.answer = { AgentMessage.Assistant(listOf(ContentBlock.Text("I am sorry.")), stopReason = StopReason.ERROR) }
            assertEquals("The online model could not write the page.", assertThrows(IllegalStateException::class.java) { runBlocking { writer.write("A", "One.") } }.message)

            model.answer = { said("I cannot write that.") }
            assertEquals(PanelWriter.NOT_A_PAGE, assertThrows(IllegalStateException::class.java) { runBlocking { writer.write("A", "One.") } }.message)

            // A long reason is cut; whatever it says, it is the model's own error text, which keeps a key out of it.
            model.answer = { AgentMessage.Assistant(listOf(ContentBlock.Text("")), StopReason.ERROR, "e".repeat(500)) }
            val cut = assertThrows(IllegalStateException::class.java) { runBlocking { writer.write("A", "One.") } }.message!!
            assertEquals("The online model could not write the page: " + "e".repeat(200) + ".", cut)

            model.failure = IOException("connection reset")
            assertEquals(
                "The online model could not be reached to write the page: connection reset.",
                assertThrows(IllegalStateException::class.java) { runBlocking { writer.write("A", "One.") } }.message,
            )
            model.failure = IOException(" ")
            assertEquals(
                "The online model could not be reached to write the page: IOException.",
                assertThrows(IllegalStateException::class.java) { runBlocking { writer.write("A", "One.") } }.message,
            )
            // The run being stopped is not a failure to report: it is the run's own end.
            model.failure = CancellationException("stopped")
            assertThrows(CancellationException::class.java) { runBlocking { writer.write("A", "One.") } }
        }
    }
}

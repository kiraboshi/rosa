package com.mobiinfer.demo.agent.ui

import com.mobiinfer.demo.agent.AgentArgError
import com.mobiinfer.demo.agent.AgentArgs
import com.mobiinfer.demo.agent.AgentToolResult
import com.mobiinfer.demo.agent.ToolCallContext
import com.mobiinfer.demo.agent.ToolExecutionMode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UiPanelTest {

    @Test
    fun aPanelIsCheckedBeforeItIsShown() {
        assertEquals(UiPanel("Rain by month", "<p>Rain</p>"), UiPanel.of("  Rain by month ", "<p>Rain</p>\n"))
        fun refusal(title: String, html: String): String? =
            assertThrows(IllegalArgumentException::class.java) { UiPanel.of(title, html) }.message

        assertEquals("Give the panel a title", refusal("  ", "<p>x</p>"))
        assertEquals("The title is at most 120 characters", refusal("x".repeat(121), "<p>x</p>"))
        assertEquals("Give the panel's HTML", refusal("A", " "))
        assertEquals(
            "The panel is at most 64 KB of HTML; keep scripts and styles short, and data small",
            refusal("A", "x".repeat(UiPanel.MAX_HTML + 1)),
        )
        assertEquals("The HTML has a stray character in it", refusal("A", "<p>a\u0000</p>"))
        // The limit itself is fine, on both.
        assertEquals(UiPanel.MAX_HTML, UiPanel.of("x".repeat(120), "x".repeat(UiPanel.MAX_HTML)).html.length)
    }

    @Test
    fun aSavedPanelComesBackOnlyWhenItIsWorthShowing() {
        assertEquals(UiPanel("T", "<p>x</p>"), UiPanel.restore("T", "<p>x</p>"))
        assertNull(UiPanel.restore("T", " "))
        assertNull(UiPanel.restore("T", "x".repeat(UiPanel.MAX_HTML + 1)))
    }
}

class UiToolTest {

    private fun call(vararg args: Pair<String, Any?>): AgentToolResult =
        runBlocking { UiTool.create().execute(ToolCallContext("c", AgentArgs(args.toMap())) {}) }

    @Test
    fun thePageTravelsBesideTheTextNotInIt() {
        val result = call("title" to "Rain by month", "html" to "<canvas></canvas>")
        // The model is told how to check the panel; the page itself travels beside these words.
        assertEquals(
            "The panel \"Rain by month\" is shown to the user in the chat (its id: c). Once its page has loaded, panel_report tells " +
                "how it is doing, and panel_inspect shows what it displays.",
            result.text,
        )
        assertEquals(UiPanel("Rain by month", "<canvas></canvas>"), result.details)
    }

    @Test
    fun aPanelCanTakeThePlaceOfOneShownAlreadyAndTheAgentIsToldTheIdToName() = runBlocking {
        val result = UiTool.create().execute(ToolCallContext("call_new", AgentArgs(mapOf("title" to "Rain", "html" to "<p>Rain</p>", "replaces" to " call_old "))) {})

        assertEquals(UiPanel("Rain", "<p>Rain</p>", "call_old"), result.details)
        assertEquals(
            "The panel \"Rain\" takes the place of the one from call_old, and is shown to the user in the chat (its id: call_new). " +
                "Once its page has loaded, panel_report tells how it is doing, and panel_inspect shows what it displays.",
            result.text,
        )
        // A blank one names nothing, a long one is refused, and what was saved comes back with it.
        assertNull(UiPanel.of("A", "<p>x</p>", "  ")!!.replaces)
        assertEquals(
            "The id of the panel to take the place of is at most ${UiPanel.MAX_ID} characters",
            assertThrows(IllegalArgumentException::class.java) { UiPanel.of("A", "<p>x</p>", "x".repeat(UiPanel.MAX_ID + 1)) }.message,
        )
        assertEquals(UiPanel("A", "<p>x</p>", "call_old"), UiPanel.restore("A", "<p>x</p>", "call_old"))
    }

    @Test
    fun whatCannotBeShownIsRefusedWithAReason() {
        // A blank page is no page; with no spec either, the model is told what to give.
        val error = assertThrows(AgentArgError::class.java) { call("title" to "A", "html" to " ") }
        assertEquals("Give the page in html, or a spec for the online model to write it from", error.message)
    }

    @Test
    fun theToolAsksForATitleAndThePage() {
        val tool = UiTool.create()
        assertEquals("render_ui", tool.name)
        assertEquals(ToolExecutionMode.PARALLEL, tool.executionMode)
        assertTrue(tool.parameters.contains("\"required\":[\"title\"]"))
        assertTrue(tool.parameters.contains("\"maxLength\":${UiTool.MAX_SPEC}"))
        // The model is pointed at the skill that says how.
        assertTrue(tool.description.contains("building-panels"))
    }

    @Test
    fun aSpecIsWrittenIntoThePageByTheOnlineModel() = runBlocking {
        var asked: Pair<String, String>? = null
        val written = UiTool.create { title, spec ->
            asked = title to spec
            "<p class=\"card\">$title</p>"
        }
        val result = written.execute(ToolCallContext("c", AgentArgs(mapOf("title" to " Rain by month ", "spec" to " Bars for each month's rainfall."))) {})

        assertEquals("Rain by month" to "Bars for each month's rainfall.", asked)
        assertEquals(UiPanel("Rain by month", "<p class=\"card\">Rain by month</p>"), result.details)
        // The model is told the same about any panel: how to check it.
        assertTrue(result.text.startsWith("The panel \"Rain by month\" is shown to the user in the chat (its id: c)."))
    }

    @Test
    fun aSpecNeedsTheOnlineModelAndNeverBoth() {
        // With no online model to write it, the page is the agent's own to write.
        val none = assertThrows(AgentArgError::class.java) { call("title" to "A", "spec" to "Something.") }
        assertEquals("A spec needs the online model, and none is saved for this app: write the page yourself in html", none.message)

        val written = UiTool.create { _, _ -> "<p>x</p>" }
        fun refusal(vararg arguments: Pair<String, Any?>): String? =
            assertThrows(AgentArgError::class.java) {
                runBlocking { written.execute(ToolCallContext("c", AgentArgs(mapOf("title" to "A", *arguments))) {}) }
            }.message

        assertEquals("Give the page in html, or a spec for the online model to write it from, not both", refusal("spec" to "One.", "html" to "<p>x</p>"))
        assertEquals("A spec is at most ${UiTool.MAX_SPEC} characters", refusal("spec" to "s".repeat(UiTool.MAX_SPEC + 1)))
    }

    @Test
    fun whatStopsTheOnlineModelIsSaidToTheAgentAsItIs() {
        val stopped = UiTool.Writer { _, _ -> throw IllegalStateException("The online model could not write the page: HTTP 429.") }
        val error = assertThrows(IllegalStateException::class.java) {
            runBlocking { UiTool.create(stopped).execute(ToolCallContext("c", AgentArgs(mapOf("title" to "A", "spec" to "One."))) {}) }
        }
        assertEquals("The online model could not write the page: HTTP 429.", error.message)
    }
}

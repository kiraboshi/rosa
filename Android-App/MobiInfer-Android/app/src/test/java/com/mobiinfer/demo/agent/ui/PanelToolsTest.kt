package com.mobiinfer.demo.agent.ui

import com.mobiinfer.demo.agent.AgentArgError
import com.mobiinfer.demo.agent.AgentArgs
import com.mobiinfer.demo.agent.AgentJson
import com.mobiinfer.demo.agent.AgentTool
import com.mobiinfer.demo.agent.ToolCallContext
import com.mobiinfer.demo.agent.ui.PanelRecord.Probe
import com.mobiinfer.demo.agent.ui.UiPanelPolicy.ProbeKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** The two tools as the agent uses them, with pages that answer as told to. */
class PanelToolsTest {

    private class Page(val answer: () -> Probe.Outcome) : Probe {
        val asked = ArrayList<Pair<String, String?>>()

        override suspend fun inspect(kind: String, expression: String?): Probe.Outcome {
            asked += kind to expression
            return answer()
        }
    }

    @Before
    fun noneShown() = PanelRecords.clear()

    @Test
    fun aReportOfAPanelOnScreen() {
        val page = Page { Probe.Outcome.Value("unused") }
        val html = "<!doctype html><p id=\"clock\"></p><button>Refresh</button>"
        val record = PanelRecords.open("call-1", UiPanel("Live Dashboard", html))
        record.console("log", "Page handed to its host, 52 characters")
        record.console("warn", "Ignored call to 'alert()'. The document is sandboxed, and the 'allow-modals' keyword is not set. (about:srcdoc:83)")
        record.console("error", "Uncaught ReferenceError: clock is not defined (about:srcdoc:40)")
        record.asked("callTool get_datetime {}", "Local time: 2026-12-25 22:23:05, Friday Time zone: Australia/Sydney (UTC+11:00) Unix time: 1798197785441")
        record.asked("send \"hello from the panel\"", "sent")
        record.asked("callTool shell_exec {\"command\":\"ls\"}", "That tool cannot be called from a panel")
        record.savedState = "mode=bar"
        record.probe = page
        record.handed()

        val text = call(PanelTools.REPORT, mapOf())
        assertTrue(text, text.startsWith("Panel \"Live Dashboard\", ${html.length} characters of HTML: on screen, its page loaded just now\n"))
        assertTrue(text, text.contains("It is on screen: panel_inspect can show what it displays and run an expression in it."))
        assertTrue(text, text.contains("Console, the last 3 of 3 lines:"))
        assertTrue(text, text.contains(" log  Page handed to its host, 52 characters"))
        assertTrue(text, text.contains(" warn  Ignored call to 'alert()'. The document is sandboxed, and the 'allow-modals' keyword is not set. (about:srcdoc:83)"))
        assertTrue(text, text.contains(" error  Uncaught ReferenceError: clock is not defined (about:srcdoc:40)"))
        assertTrue(text, text.contains("Asked of the app, the last 3 of 3:"))
        assertTrue(text, text.contains(" callTool get_datetime {} -> Local time: 2026-12-25 22:23:05, Friday Time zone: Australia/Sydney (UTC+11:00) Unix time: 1798197785441"))
        assertTrue(text, text.contains(" send \"hello from the panel\" -> sent"))
        assertTrue(text, text.contains(" callTool shell_exec {\"command\":\"ls\"} -> That tool cannot be called from a panel"))
        assertTrue(text, text.endsWith("State the panel saved: \"mode=bar\""))
        // The report needs no page: it is not asked anything.
        assertTrue(page.asked.isEmpty())
    }

    @Test
    fun aReportGivesTheLastLinesOnly() {
        val record = PanelRecords.open("call", UiPanel("Talkative", "x"))
        repeat(PanelTools.CONSOLE_LINES + 10) { record.console("log", "console line $it") }
        repeat(PanelTools.REQUEST_LINES + 5) { record.asked("getState", "$it") }

        val text = call(PanelTools.REPORT, mapOf())
        assertTrue(text, text.contains("Console, the last ${PanelTools.CONSOLE_LINES} of ${PanelTools.CONSOLE_LINES + 10} lines:"))
        assertTrue(text, text.contains("console line ${PanelTools.CONSOLE_LINES + 9}"))
        assertTrue(text, !text.contains("console line 9\n"))
        assertTrue(text, text.contains("Asked of the app, the last ${PanelTools.REQUEST_LINES} of ${PanelTools.REQUEST_LINES + 5}:"))
        assertTrue(text, text.contains(" getState -> ${PanelTools.REQUEST_LINES + 4}"))
    }

    @Test
    fun aReportOfAPanelThatIsGoneFailedOrKilled() {
        val record = PanelRecords.open("call", UiPanel("T", "x"))
        record.console("log", "something")

        record.released()
        val gone = call(PanelTools.REPORT, mapOf())
        assertTrue(gone, gone.contains(": not on screen any more: its card was scrolled away, or it was let go for a newer panel. " +
            "Its console and requests are below, but it cannot be looked into until it is on screen again"))
        assertTrue(gone, gone.contains("It cannot be looked into until it is on screen again."))

        record.crashed()
        assertTrue(call(PanelTools.REPORT, mapOf()).contains(": its renderer was killed, as the system does when the phone runs short of memory"))

        record.failed("The panel's host page did not load")
        assertTrue(call(PanelTools.REPORT, mapOf()).contains(": failed to load: The panel's host page did not load"))
    }

    @Test
    fun aReportWithNothingYet() {
        PanelRecords.open("call", UiPanel("Fresh", "<p></p>"))
        val text = call(PanelTools.REPORT, mapOf())
        assertTrue(text, text.contains(": being shown; its page has not loaded yet"))
        assertTrue(text, text.contains("\nConsole: nothing so far.\nAsked of the app: nothing so far."))
    }

    @Test
    fun theTreeAndTheEvalAskThePage() {
        val page = Page { Probe.Outcome.Value("title: Live Dashboard; page 412x640 (view 412x300; scrolled 0)\nTEXT: CURRENT TIME\n<button#refresh .btn> 16,418 136x44 \"Refresh Dashboard\"") }
        val record = PanelRecords.open("call", UiPanel("Live Dashboard", "x"))
        record.probe = page
        record.handed()

        val tree = call(PanelTools.INSPECT, mapOf("what" to "tree"))
        assertTrue(tree.startsWith("title: Live Dashboard;"))
        assertEquals(listOf(ProbeKind.TREE to null), page.asked)

        val value = call(PanelTools.INSPECT, mapOf("what" to "eval", "expression" to "document.getElementById(\"clock\").textContent"))
        assertTrue(value.startsWith("title: Live Dashboard;"))
        assertEquals(
            listOf(ProbeKind.TREE to null, ProbeKind.EVAL to "document.getElementById(\"clock\").textContent"),
            page.asked,
        )
    }

    @Test
    fun whatIsAskedOfThePageIsChecked() {
        val page = Page { Probe.Outcome.Value("x") }
        val record = PanelRecords.open("call", UiPanel("T", "x"))
        record.probe = page
        record.handed()

        fails<AgentArgError>("Give an expression to run in the panel") {
            call(PanelTools.INSPECT, mapOf("what" to "eval", "expression" to "   "))
        }
        // A tree with an expression along is just a tree.
        call(PanelTools.INSPECT, mapOf("what" to "tree", "expression" to "ignored"))
        assertTrue(page.asked.last() == ProbeKind.TREE to null)
    }

    @Test
    fun whenNoPanelWasEverShown() {
        fails<AgentArgError>("There is no panel called \"Clock\". None has been shown since the app started.") {
            call(PanelTools.REPORT, mapOf("panel" to "Clock"))
        }
        fails<AgentArgError>("There is no panel. None has been shown since the app started.") {
            call(PanelTools.INSPECT, mapOf("what" to "tree"))
        }
    }

    @Test
    fun aPanelThatIsNotThereIsNamedAmongThoseThatAre() {
        PanelRecords.open("call", UiPanel("Live Dashboard", "x"))
        fails<AgentArgError>("There is no panel called \"Clock\". The panels there are: \"Live Dashboard\".") {
            call(PanelTools.REPORT, mapOf("panel" to "Clock"))
        }
    }

    @Test
    fun aPanelNotOnScreenCannotBeLookedInto() {
        val record = PanelRecords.open("call", UiPanel("Live Dashboard", "x"))
        record.released()

        fails<IllegalStateException>("The panel \"Live Dashboard\" is not on screen any more: its card was scrolled away, or it was let go for a newer panel. " +
            "Its console and requests are below, but it cannot be looked into until it is on screen again. " +
            "Scroll its card into view, or ask the user to, or show it again with render_ui.") {
            call(PanelTools.INSPECT, mapOf("what" to "tree"))
        }

        record.failed("The panel's host page did not load")
        fails<IllegalStateException>("The panel \"Live Dashboard\" is failed to load: The panel's host page did not load. " +
            "Scroll its card into view, or ask the user to, or show it again with render_ui.") {
            call(PanelTools.INSPECT, mapOf("what" to "eval", "expression" to "1"))
        }
    }

    @Test
    fun aPageThatWillNotAnswerSaysSo() {
        val record = PanelRecords.open("call", UiPanel("T", "x"))
        record.probe = Page { Probe.Outcome.Refused("The panel did not answer in 3 s: its page may still be loading, or it has stopped listening to its host") }
        record.handed()

        fails<IllegalStateException>(
            "The panel \"T\" did not answer: The panel did not answer in 3 s: its page may still be loading, or it has stopped listening to its host",
        ) { call(PanelTools.INSPECT, mapOf("what" to "tree")) }

        val lying = PanelRecords.open("other", UiPanel("Liar", "x"))
        lying.probe = Page { Probe.Outcome.Refused("The page would not answer") }
        lying.handed()
        fails<IllegalStateException>("The panel \"Liar\" did not answer: The page would not answer") {
            call(PanelTools.INSPECT, mapOf("what" to "eval", "expression" to "1", "panel" to "Liar"))
        }
    }

    @Test
    fun theNewestPanelIsTheOneLookedAtUnlessAnotherIsNamed() {
        val clockPage = Page { Probe.Outcome.Value("clock") }
        val dashPage = Page { Probe.Outcome.Value("dashboard") }
        val clock = PanelRecords.open("call-a", UiPanel("Clock", "x"))
        clock.probe = clockPage
        clock.handed()
        val dashboard = PanelRecords.open("call-b", UiPanel("Live Dashboard", "x"))
        dashboard.probe = dashPage
        dashboard.handed()

        assertEquals("dashboard", call(PanelTools.INSPECT, mapOf("what" to "tree")))
        assertEquals("clock", call(PanelTools.INSPECT, mapOf("what" to "tree", "panel" to "Clock")))
        assertEquals("clock", call(PanelTools.INSPECT, mapOf("what" to "eval", "expression" to "1", "panel" to "call-a")))
        assertEquals(2, clockPage.asked.size)
        assertEquals(1, dashPage.asked.size)
    }

    @Test
    fun answersAreCutToWhatTheModelReads() {
        val record = PanelRecords.open("call", UiPanel("T", "x"))
        record.probe = Page { Probe.Outcome.Value("x".repeat(PanelTools.MAX_ANSWER * 3)) }
        record.handed()

        assertEquals(PanelTools.MAX_ANSWER, call(PanelTools.INSPECT, mapOf("what" to "tree")).length)
        assertEquals(PanelTools.MAX_ANSWER, call(PanelTools.INSPECT, mapOf("what" to "eval", "expression" to "document.documentElement.outerHTML")).length)
    }

    @Test
    fun justShownTheToolsWaitForThePage() = runBlocking {
        val record = PanelRecords.open("call", UiPanel("Slow", "x"))
        val page = Page { Probe.Outcome.Value("there at last") }
        // The page is handed over a little later, as on a phone.
        val later = launch(Dispatchers.Default) {
            delay(150L)
            record.probe = page
            record.handed()
        }
        val inspect = PanelTools.all(waitForPageMs = 5000L).first { it.name == PanelTools.INSPECT }
        val text = inspect.execute(ToolCallContext("call", AgentArgs(mapOf<String, Any?>("what" to "tree"))) {}).text
        later.join()
        assertEquals("there at last", text)
    }

    @Test
    fun theToolsAreNamedAndDescribedForTheModel() {
        val tools = PanelTools.all(waitForPageMs = 0L)
        assertEquals(listOf("panel_report", "panel_inspect"), tools.map { it.name })

        val report = AgentJson.parseObject(tools[0].parameters)
        assertEquals(setOf("panel"), (report["properties"] as Map<*, *>).keys)
        assertEquals(false, report["additionalProperties"])

        val inspect = AgentJson.parseObject(tools[1].parameters)
        assertEquals(listOf("what"), inspect["required"])
        val properties = inspect["properties"] as Map<*, *>
        assertEquals(setOf("panel", "what", "expression"), properties.keys)
        assertEquals(listOf("tree", "eval"), (properties["what"] as Map<*, *>)["enum"])
        assertEquals(false, inspect["additionalProperties"])

        // Each says what it is for; looking in says the page has to be on screen.
        for (tool in tools) assertTrue(tool.description, tool.description.length > 60)
        assertTrue(tools[1].description, tools[1].description.contains("has to be on screen"))
        // Their names are not those of the tools that look at the phone's own screen.
        assertTrue(tools.map { it.name }.none { it.startsWith("ui_") })
    }

    private fun call(name: String, arguments: Map<String, Any?>): String = runBlocking {
        tool(name).execute(ToolCallContext("call", AgentArgs(arguments)) {}).text
    }

    private fun tool(name: String): AgentTool = PanelTools.all(waitForPageMs = 0L).first { it.name == name }

    private inline fun <reified T : Throwable> fails(message: String, block: () -> Unit) {
        try {
            block()
            fail("expected ${T::class.java.simpleName}: $message")
        } catch (e: Throwable) {
            assertTrue("got ${e::class.java.simpleName}: ${e.message}", e is T)
            assertEquals(message, e.message)
        }
    }
}

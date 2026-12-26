package com.mobiinfer.demo.agent.ui

import com.mobiinfer.demo.agent.ui.PanelRecord.Phase
import com.mobiinfer.demo.agent.ui.PanelRecord.Probe
import com.mobiinfer.demo.agent.ui.UiPanelPolicy.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PanelRecordsTest {

    @Before
    fun noneShown() = PanelRecords.clear()

    @Test
    fun aRecordForEveryPanelShownAndTheSameOneWhenShownAgain() {
        val panel = UiPanel("Clock", "<p>the time</p>")
        val first = PanelRecords.open("call-1", panel)
        first.handed()
        first.console("error", "Uncaught ReferenceError: clock is not defined")
        first.released()

        // Shown again, the page is on its way once more; what it said before is still there.
        val again = PanelRecords.open("call-1", panel)
        assertSame(first, again)
        assertEquals(Phase.LOADING, again.phase)
        assertEquals("Uncaught ReferenceError: clock is not defined", again.consoleLines().single().text)
        assertNull(again.probe)

        assertEquals(1, PanelRecords.all().size)
        assertSame(PanelRecords.open("call-2", panel), PanelRecords.find("call-2"))
        assertEquals(2, PanelRecords.all().size)
    }

    @Test
    fun whatThePageSaidAndAskedIsKeptWithinBounds() {
        val record = PanelRecords.open("call", UiPanel("T", "x"))
        repeat(PanelRecord.MAX_CONSOLE + 5) { record.console("log", "line $it") }
        assertEquals(PanelRecord.MAX_CONSOLE, record.consoleLines().size)
        assertEquals("line ${PanelRecord.MAX_CONSOLE + 4}", record.consoleLines().last().text)
        assertEquals("line 5", record.consoleLines().first().text)

        repeat(PanelRecord.MAX_EXCHANGES + 3) { record.asked("callTool calculator {}", "$it") }
        assertEquals(PanelRecord.MAX_EXCHANGES, record.requests().size)
        assertEquals("${PanelRecord.MAX_EXCHANGES + 2}", record.requests().last().answer)

        record.console("warn", "x".repeat(1000))
        assertEquals(PanelRecord.MAX_LINE, record.consoleLines().last().text.length)
        record.asked("send " + "y".repeat(1000), "z".repeat(1000))
        assertEquals(PanelRecord.MAX_LINE, record.requests().last().request.length)
        assertEquals(PanelRecord.MAX_LINE, record.requests().last().answer.length)
    }

    @Test
    fun thePhasesARecordGoesThrough() {
        val record = PanelRecords.open("call", UiPanel("T", "x"))
        assertEquals(Phase.LOADING, record.phase)
        assertNull(record.note)

        val probe = object : Probe {
            override suspend fun inspect(kind: String, expression: String?) = Probe.Outcome.Value("x")
        }
        record.probe = probe
        record.handed()
        assertEquals(Phase.LIVE, record.phase)
        assertTrue(record.handedAtMs > 0L)

        record.released()
        assertEquals(Phase.RELEASED, record.phase)
        assertNull(record.probe)

        // Let go after it failed does not undo the failure; why it failed stays.
        record.failed("The panel's host page did not load")
        assertEquals(Phase.FAILED, record.phase)
        assertEquals("The panel's host page did not load", record.note)
        record.released()
        assertEquals(Phase.FAILED, record.phase)

        record.crashed()
        assertEquals(Phase.CRASHED, record.phase)

        // Let go before its page ever came is a release, not a failure.
        val never = PanelRecords.open("never", UiPanel("T", "x"))
        never.released()
        assertEquals(Phase.RELEASED, never.phase)
        assertNull(never.note)
    }

    @Test
    fun findingAPanelByIdTitleOrTheNewest() {
        val clock = PanelRecords.open("call-a", UiPanel("Clock", "x"))
        val dashboard = PanelRecords.open("call-b", UiPanel("Live Dashboard", "x"))

        assertSame(dashboard, PanelRecords.find(null))
        assertSame(dashboard, PanelRecords.find("  "))
        assertSame(clock, PanelRecords.find("call-a"))
        assertSame(dashboard, PanelRecords.find("live dashboard"))
        assertSame(clock, PanelRecords.find(" clo "))
        assertNull(PanelRecords.find("nothing here"))
    }

    @Test
    fun onlyTheNewestPanelsAreKept() {
        repeat(PanelRecords.MAX_PANELS + 2) { PanelRecords.open("call-$it", UiPanel("Panel $it", "x")) }
        assertEquals(PanelRecords.MAX_PANELS, PanelRecords.all().size)
        assertNull(PanelRecords.find("call-0"))
        assertNull(PanelRecords.find("call-1"))
        assertEquals("call-${PanelRecords.MAX_PANELS + 1}", PanelRecords.find(null)!!.callId)
    }

    @Test
    fun requestsInTheirShortForm() {
        assertEquals("send \"hello\"", PanelRecord.describe(Request.Send("hello")))
        assertEquals(
            "callTool calculator {\"expression\":\"2 + 2\"}",
            PanelRecord.describe(Request.CallTool("calculator", mapOf("expression" to "2 + 2"))),
        )
        assertEquals("getState", PanelRecord.describe(Request.GetState))
        assertEquals("setState \"mode=bar\"", PanelRecord.describe(Request.SetState("mode=bar")))
        assertEquals("inspected", PanelRecord.describe(Request.Inspected(ok = true, value = "x", error = null)))

        // Quotes and newlines inside, and a length beyond which it is cut.
        assertEquals("send \"a\\\"b\"", PanelRecord.describe(Request.Send("a\"b")))
        assertEquals("send \"line one line two\"", PanelRecord.describe(Request.Send("line one\nline two")))
        assertEquals("send \"" + "x".repeat(140) + "\"", PanelRecord.describe(Request.Send("x".repeat(300))))
    }
}

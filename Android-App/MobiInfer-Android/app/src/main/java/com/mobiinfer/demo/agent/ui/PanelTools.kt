package com.mobiinfer.demo.agent.ui

import com.mobiinfer.demo.agent.AgentArgError
import com.mobiinfer.demo.agent.AgentTool
import com.mobiinfer.demo.agent.AgentToolResult
import com.mobiinfer.demo.agent.ui.PanelRecord.Phase
import com.mobiinfer.demo.agent.ui.PanelRecord.Probe
import com.mobiinfer.demo.agent.ui.UiPanelPolicy.ProbeKind
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The agent's ways of looking at a panel it designed, to debug it. What the
 * page has said and asked needs only the panel's record; looking into the
 * page needs it on screen, and the tool says so when it is not.
 *
 * Two tools, leanly worded: every tool's text is read by the model on every
 * turn, and the whole set has a ceiling.
 */
internal object PanelTools {
    const val REPORT = "panel_report"
    const val INSPECT = "panel_inspect"

    /** How long a tool waits for a page just shown to be handed over. */
    const val WAIT_FOR_PAGE_MS = 3000L

    /** The most of the outline, or of a value, that goes back to the model. */
    const val MAX_ANSWER = 8000

    const val CONSOLE_LINES = 40
    const val REQUEST_LINES = 20

    private const val WHICH =
        "\"panel\":{\"type\":\"string\",\"description\":\"Title or tool-call id of the panel; left out, the latest.\"}"

    fun all(waitForPageMs: Long = WAIT_FOR_PAGE_MS): List<AgentTool> = listOf(report(waitForPageMs), inspect(waitForPageMs))

    fun report(waitForPageMs: Long = WAIT_FOR_PAGE_MS) = AgentTool(
        name = REPORT,
        label = "Panel report",
        description = "How a panel shown with render_ui is doing: whether its page is on screen, its console with errors, " +
            "what it asked of the app and got back, and its saved state.",
        parameters = """{"type":"object","properties":{$WHICH},"additionalProperties":false}""",
    ) {
        val record = pick(args.optionalString("panel"))
        // Just shown: its page may still be on its way.
        record.awaitHanded(waitForPageMs)
        AgentToolResult.text(PanelDossier.report(record, CONSOLE_LINES, REQUEST_LINES))
    }

    fun inspect(waitForPageMs: Long = WAIT_FOR_PAGE_MS) = AgentTool(
        name = INSPECT,
        label = "Panel inspect",
        description = "Looks into a panel shown with render_ui, which has to be on screen. what \"tree\": its visible " +
            "text, and each button and field with its position and value. what \"eval\": runs JavaScript in its page, " +
            "such as document.getElementById(\"clock\").textContent, and returns what it comes to.",
        parameters = """{"type":"object","required":["what"],"properties":{$WHICH,""" +
            """"what":{"type":"string","enum":["${ProbeKind.TREE}","${ProbeKind.EVAL}"]},""" +
            """"expression":{"type":"string","description":"For \"eval\", such as document.title or count.",""" +
            """"maxLength":${UiPanelPolicy.MAX_EXPRESSION}}},"additionalProperties":false}""",
    ) {
        val record = pick(args.optionalString("panel"))
        val what = args.string("what")
        val expression = args.optionalString("expression")
        if (what != ProbeKind.TREE && what != ProbeKind.EVAL) throw AgentArgError("what is \"tree\" or \"eval\"")
        if (what == ProbeKind.EVAL && expression.isNullOrBlank()) throw AgentArgError("Give an expression to run in the panel")
        // Only an evaluation carries the expression.
        AgentToolResult.text(look(record, waitForPageMs, what, expression?.takeIf { what == ProbeKind.EVAL }))
    }

    private fun pick(query: String?): PanelRecord =
        PanelRecords.find(query) ?: throw AgentArgError(PanelDossier.unknown(query, PanelRecords.all()))

    /** Asks the page; a page not on screen, or one that will not answer, is reported as such. */
    private suspend fun look(record: PanelRecord, waitForPageMs: Long, kind: String, expression: String?): String {
        record.awaitHanded(waitForPageMs)
        val probe = record.probe ?: throw IllegalStateException(PanelDossier.notOnScreen(record))
        return when (val outcome = probe.inspect(kind, expression)) {
            is Probe.Outcome.Value -> outcome.text.take(MAX_ANSWER)
            is Probe.Outcome.Refused -> throw IllegalStateException("The panel \"${record.panel.title}\" did not answer: ${outcome.reason}")
        }
    }

    private suspend fun PanelRecord.awaitHanded(millis: Long) {
        val until = System.currentTimeMillis() + millis
        while (phase == Phase.LOADING && System.currentTimeMillis() < until) delay(50L)
    }
}

/** A panel's record as the agent reads it. */
internal object PanelDossier {
    fun report(
        record: PanelRecord,
        consoleLines: Int = PanelTools.CONSOLE_LINES,
        requests: Int = PanelTools.REQUEST_LINES,
        now: Long = System.currentTimeMillis(),
    ): String {
        val lines = ArrayList<String>()
        lines += "Panel \"${record.panel.title}\", ${record.panel.html.length} characters of HTML: ${phase(record, now)}"
        lines += if (record.probe != null) "It is on screen: panel_inspect can show what it displays and run an expression in it."
        else "It cannot be looked into until it is on screen again."
        val console = record.consoleLines().takeLast(consoleLines)
        lines += if (console.isEmpty()) {
            "Console: nothing so far."
        } else {
            "Console, the last ${console.size} of ${record.consoleLines().size} lines:" + console.joinToString("") {
                "\n  ${clock(it.atMs)} ${it.level}  ${it.text}"
            }
        }
        val asked = record.requests().takeLast(requests)
        lines += if (asked.isEmpty()) {
            "Asked of the app: nothing so far."
        } else {
            "Asked of the app, the last ${asked.size} of ${record.requests().size}:" + asked.joinToString("") {
                "\n  ${clock(it.atMs)} ${it.request} -> ${it.answer}"
            }
        }
        record.savedState?.let { lines += "State the panel saved: \"${it.take(200)}\"" }
        return lines.joinToString("\n")
    }

    fun phase(record: PanelRecord, now: Long = System.currentTimeMillis()): String = when (record.phase) {
        Phase.LOADING -> "being shown; its page has not loaded yet"
        Phase.LIVE -> "on screen, its page loaded ${age(record.handedAtMs, now)}"
        Phase.RELEASED -> "not on screen any more: its card was scrolled away, or it was let go for a newer panel. " +
            "Its console and requests are below, but it cannot be looked into until it is on screen again"
        Phase.FAILED -> "failed to load" + (record.note?.let { ": $it" } ?: "")
        Phase.CRASHED -> "its renderer was killed, as the system does when the phone runs short of memory; " +
            "it cannot be looked into until it is on screen again"
    }

    fun unknown(query: String?, known: List<PanelRecord>): String {
        val which = query?.let { " called \"$it\"" } ?: ""
        val titles = known.map { "\"${it.panel.title}\"" }
        return if (titles.isEmpty()) {
            "There is no panel$which. None has been shown since the app started."
        } else {
            "There is no panel$which. The panels there are: ${titles.joinToString(", ")}."
        }
    }

    fun notOnScreen(record: PanelRecord): String =
        "The panel \"${record.panel.title}\" is ${phase(record)}. Scroll its card into view, or ask the user to, or show it again with render_ui."

    private fun age(atMs: Long, now: Long): String {
        val seconds = ((now - atMs) / 1000L).coerceAtLeast(0L)
        return if (seconds < 3L) "just now" else "$seconds s ago"
    }

    private fun clock(atMs: Long): String = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(atMs))
}

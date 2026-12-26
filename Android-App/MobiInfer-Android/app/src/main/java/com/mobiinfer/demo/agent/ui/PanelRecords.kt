package com.mobiinfer.demo.agent.ui

import com.mobiinfer.demo.agent.AgentJson
import java.util.ArrayList

/**
 * What the app knows about one panel the agent has shown: whether its page
 * is on screen, what it has said of itself, and what it has asked of the app.
 *
 * The agent reads it to debug what it designed. It outlives the panel's
 * WebView, which goes when its card leaves the screen: the console and the
 * requests are still there, but the page can only be looked into while
 * [probe] is set, which is while it is on screen.
 */
class PanelRecord(val callId: String, val panel: UiPanel, val createdAt: Long) {
    enum class Phase {
        /** The WebView is made; the page has not been handed over yet. */
        LOADING,

        /** On screen, its page handed over. */
        LIVE,

        /** Its card left the screen, or it was let go for a newer panel. */
        RELEASED,

        /** Its host page did not load. */
        FAILED,

        /** The system killed its renderer, as it does when memory runs short. */
        CRASHED,
    }

    class ConsoleLine(val atMs: Long, val level: String, val text: String)

    /** One request the page made of the app, and what came back: the value, or why not. */
    class Exchange(val atMs: Long, val request: String, val answer: String)

    /** How the app looks into the page while it is on screen. */
    interface Probe {
        sealed class Outcome {
            class Value(val text: String) : Outcome()

            class Refused(val reason: String) : Outcome()
        }

        /** Asks the page for [UiPanelPolicy.ProbeKind] on the main thread; [expression] only for an evaluation. */
        suspend fun inspect(kind: String, expression: String?): Outcome
    }

    @Volatile
    var phase: Phase = Phase.LOADING

    @Volatile
    var handedAtMs: Long = 0L

    /** Why it failed, when it did. */
    @Volatile
    var note: String? = null

    @Volatile
    var savedState: String? = null

    @Volatile
    var probe: Probe? = null

    private val console = ArrayList<ConsoleLine>()
    private val exchanges = ArrayList<Exchange>()

    fun console(level: String, text: String) = synchronized(console) {
        console += ConsoleLine(System.currentTimeMillis(), level, text.take(MAX_LINE))
        while (console.size > MAX_CONSOLE) console.removeAt(0)
    }

    fun asked(request: String, answer: String) = synchronized(exchanges) {
        exchanges += Exchange(System.currentTimeMillis(), request.take(MAX_LINE), answer.take(MAX_LINE))
        while (exchanges.size > MAX_EXCHANGES) exchanges.removeAt(0)
    }

    fun handed() {
        handedAtMs = System.currentTimeMillis()
        phase = Phase.LIVE
    }

    fun released() {
        probe = null
        if (phase == Phase.LOADING || phase == Phase.LIVE) phase = Phase.RELEASED
    }

    fun failed(reason: String) {
        probe = null
        note = reason
        phase = Phase.FAILED
    }

    fun crashed() {
        probe = null
        phase = Phase.CRASHED
    }

    fun consoleLines(): List<ConsoleLine> = synchronized(console) { console.toList() }

    fun requests(): List<Exchange> = synchronized(exchanges) { exchanges.toList() }

    companion object {
        const val MAX_CONSOLE = 200
        const val MAX_EXCHANGES = 60
        const val MAX_LINE = 400

        /** A request in the record's short form: the kind, and what it carried. */
        fun describe(request: UiPanelPolicy.Request): String = when (request) {
            is UiPanelPolicy.Request.Send -> "send " + quoted(request.text)
            is UiPanelPolicy.Request.CallTool -> "callTool " + request.name + " " + AgentJson.write(request.args).take(160)
            UiPanelPolicy.Request.GetState -> "getState"
            UiPanelPolicy.Request.Subscribe -> "subscribe"
            UiPanelPolicy.Request.Unsubscribe -> "unsubscribe"
            is UiPanelPolicy.Request.SetState -> "setState " + quoted(request.state)
            is UiPanelPolicy.Request.Inspected -> "inspected"
        }

        private fun quoted(text: String): String = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").take(140) + "\""
    }
}

/**
 * The panels the agent has shown, by the tool call that showed each, for as
 * long as the app runs. The newest are kept; the oldest go past [MAX_PANELS].
 */
object PanelRecords {
    const val MAX_PANELS = 20

    private val records = LinkedHashMap<String, PanelRecord>()

    /** The record of the panel shown by [callId], made if there is none yet; shown again, the same record goes on. */
    @Synchronized
    fun open(callId: String, panel: UiPanel): PanelRecord {
        val known = records.remove(callId)
        val record = known ?: PanelRecord(callId, panel, System.currentTimeMillis())
        record.phase = PanelRecord.Phase.LOADING
        record.note = null
        records[callId] = record
        while (records.size > MAX_PANELS) records.remove(records.keys.first())
        return record
    }

    /** The panel asked for by [query]: its call id, or its title; the newest when null. */
    @Synchronized
    fun find(query: String?): PanelRecord? {
        if (query.isNullOrBlank()) return records.values.lastOrNull()
        val wanted = query.trim()
        return records[wanted]
            ?: records.values.firstOrNull { it.panel.title.equals(wanted, ignoreCase = true) }
            ?: records.values.lastOrNull { it.panel.title.contains(wanted, ignoreCase = true) }
    }

    @Synchronized
    fun all(): List<PanelRecord> = records.values.toList()

    @Synchronized
    fun clear() = records.clear()
}

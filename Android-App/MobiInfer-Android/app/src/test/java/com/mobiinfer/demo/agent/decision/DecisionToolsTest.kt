package com.mobiinfer.demo.agent.decision

import com.mobiinfer.demo.agent.AgentArgs
import com.mobiinfer.demo.agent.AgentJson
import com.mobiinfer.demo.agent.AppEvent
import com.mobiinfer.demo.agent.AgentTool
import com.mobiinfer.demo.agent.AgentToolResult
import com.mobiinfer.demo.agent.ToolCallContext
import com.mobiinfer.demo.agent.device.Capability
import com.mobiinfer.demo.agent.device.CapabilityRefused
import com.mobiinfer.demo.agent.device.Consent
import com.mobiinfer.demo.agent.device.ConsentStore
import com.mobiinfer.demo.agent.device.FakePreferences
import com.mobiinfer.demo.agent.extend.AuditLog
import com.mobiinfer.demo.agent.extend.Screen
import com.mobiinfer.demo.agent.extend.guardWith
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date

/** The tools by which the agent writes rules: what the user sees first, and what is saved. */
class DecisionToolsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val screen = Screen()

    private val prefs = FakePreferences()

    private val consent = ConsentStore(prefs)

    private val gate = DecisionGate(guardWith(screen, consent))

    // Made per test, once the temporary folder exists.
    private lateinit var audit: AuditLog
    private lateinit var store: DecisionStore
    private lateinit var ledger: DecisionLedger
    private lateinit var engine: DecisionEngine
    private lateinit var tools: DecisionTools

    private val acted = ArrayList<String>()

    private var verdict: Verdict = Verdict.Decided("failed", 0.91, "The result reports an error.")

    private var recent = listOf<AppEvent>()

    /** What the agent gives for its first rule: a failed tool is worth telling the user about. */
    private val written = mapOf<String, Any?>(
        "name" to "tool-failed",
        "description" to "Lets the user know when a tool fails.",
        "on" to listOf("tool_finished"),
        "labels" to listOf("failed", "fine"),
        "guidance" to "failed: the tool's result reports an error, a timeout or a refusal.\nfine: it did what was asked.",
        "actions" to mapOf("failed" to "notify:Heads up|A tool failed: {event}", "fine" to "log:nothing to see: {event}"),
        "when" to "/error|failed/i",
        "confidence" to 0.8,
    )

    @Before
    fun made() {
        consent.set(Capability.DECISIONS, Consent.ASK)
        audit = AuditLog(File(tempFolder.root, "decision-audit.jsonl"))
        store = DecisionStore(File(tempFolder.root, "decisions"))
        ledger = DecisionLedger(prefs) { "2026-12-26" }
        // A real engine, so that trying a rule goes the way it will on the phone.
        engine = DecisionEngine(
            events = MutableSharedFlow<AppEvent>(),
            rules = { emptyList() },
            classifier = { Classifier { _, _ -> verdict } },
            remote = { false },
            leave = { true },
            allowed = { true },
            actions = object : DecisionEngine.Actions {
                override suspend fun notify(title: String, text: String) = "notified".also { acted += "notify" }
                override suspend fun prompt(text: String) = "prompted".also { acted += "prompt" }
                override suspend fun steer(text: String) = "steered".also { acted += "steer" }
                override suspend fun tool(name: String, args: Map<String, Any?>) = "tool".also { acted += "tool" }
                override fun log(text: String) {
                    acted += "log"
                }
            },
            ledger = ledger,
            audit = audit,
            scope = CoroutineScope(Dispatchers.Unconfined),
        )
        tools = DecisionTools(
            store = store,
            ledger = ledger,
            recent = { recent },
            engine = { engine },
            gate = gate,
            audit = audit,
            texts = TEXTS,
            sends = { rule -> if (rule.classifier == DecisionStore.LOCAL) "the model on the phone" else "OpenRouter (test/model)" },
            clock = { 1L },
        )
    }

    private fun tool(name: String): AgentTool = tools.all.single { it.name == name }

    private suspend fun call(name: String, args: Map<String, Any?> = emptyMap()): String =
        tool(name).execute(ToolCallContext("call-1", AgentArgs(args)) {}).text

    @Test
    fun theGroupHoldsTheFiveToolsAndNothingElseDoes() {
        assertEquals(listOf("list_decisions", "write_decision", "delete_decision", "recent_events", "try_decision"), tools.all.map { it.name })
        assertEquals(DecisionStore.Action.KINDS, listOf("notify", "prompt", "steer", "tool", "log"))
    }

    @Test
    fun writingARuleShowsTheUserWhatItReadsAndWhereItIsSentThenSavesItOn() = runBlocking {
        val said = call("write_decision", written)

        // One approval, with the whole file and four lines saying what it is.
        val approval = screen.approvals.single()
        assertEquals("Save rule \"tool-failed\"?", approval.first)
        val lines = approval.second.associate { it.first to it.second }
        assertEquals("Lets the user know when a tool fails.", lines["What it does"])
        assertEquals("tool_finished (only when /error|failed/i)", lines["Listens for"])
        assertEquals("OpenRouter (test/model)", lines["Judged by"])
        assertEquals("failed=notify:Heads up|A tool failed: {event}; fine=log:nothing to see: {event}", lines["Acts"])
        assertTrue(lines["Source"]!!.endsWith(" characters"))
        assertTrue(approval.third.startsWith("---\nname: tool-failed\n"))
        assertTrue(approval.third.contains("on: tool_finished\nwhen: /error|failed/i\nlabels: failed, fine\nconfidence: 0.8\n"))
        assertTrue(approval.third.endsWith("---\nfailed: the tool's result reports an error, a timeout or a refusal.\nfine: it did what was asked.\n"))

        val rule = store.read("tool-failed")
        assertEquals(0.8, rule.confidence, 0.0)
        assertEquals("/error|failed/i", rule.filterText)
        // The user has just allowed it: it runs from now on.
        assertTrue(ledger.isEnabled("tool-failed"))
        assertEquals(1, store.list().size)
        assertTrue(said, said.contains("saved and switched on"))
        assertEquals("write_decision", AgentJson.parseObject(audit.read().single())["action"])
    }

    @Test
    fun aChangedRuleKeepsTheSwitchItHad() = runBlocking {
        call("write_decision", written)
        ledger.setEnabled("tool-failed", false)
        screen.approvals.clear()

        val said = call("write_decision", written + ("confidence" to 0.9))

        assertEquals("Change rule \"tool-failed\"?", screen.approvals.single().first)
        assertFalse(ledger.isEnabled("tool-failed"))
        assertEquals(0.9, store.read("tool-failed").confidence, 0.0)
        assertTrue(said, said.contains("switched off, as it was"))
    }

    @Test
    fun aRuleJudgedOnThePhoneTellsTheUserSo() = runBlocking {
        call("write_decision", written + ("classifier" to "local"))

        assertEquals("the model on the phone", screen.approvals.single().second.associate { it.first to it.second }["Judged by"])
        assertEquals(DecisionStore.LOCAL, store.read("tool-failed").classifier)
    }

    @Test
    fun aRuleTheUserDoesNotApproveIsNotWritten() = runBlocking {
        screen.approves = false

        val refused = assertThrows(CapabilityRefused::class.java) { runBlocking { call("write_decision", written) } }

        assertEquals(DecisionGate.DECLINED, refused.message)
        assertTrue(store.list().isEmpty())
        assertFalse(ledger.isEnabled("tool-failed"))
        assertTrue(audit.read().isEmpty())
    }

    @Test
    fun withNobodyToApproveNothingIsWritten() = runBlocking {
        val alone = DecisionTools(store, ledger, { recent }, { engine }, DecisionGate(guardWith(null, consent)), audit, TEXTS, { "nowhere" }, { 1L })
        val refused = assertThrows(CapabilityRefused::class.java) {
            runBlocking { alone.all.single { it.name == "write_decision" }.execute(ToolCallContext("c", AgentArgs(written)) {}) }
        }
        assertEquals(DecisionGate.NOBODY, refused.message)
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun whatIsNotARuleIsRefusedBeforeTheUserSeesIt() {
        val bad = listOf(
            written + ("labels" to listOf("only")),
            written + ("on" to listOf("telepathy")),
            written + ("on" to emptyList<String>()),
            written + ("actions" to mapOf("other" to "notify:x")),
            written + ("actions" to mapOf("failed" to "shout:loud")),
            written + ("actions" to mapOf("failed" to "tool:x:[1]")),
            written + ("actions" to "failed=notify:x"),
            written + ("confidence" to 1.5),
            written + ("guidance" to " "),
            written + ("name" to "not ok"),
            written + ("classifier" to "oracle"),
        )
        for (args in bad) {
            assertThrows("${args["labels"]} ${args["on"]} ${args["actions"]}", IllegalArgumentException::class.java) {
                runBlocking { call("write_decision", args) }
            }
        }
        assertTrue(screen.approvals.isEmpty())
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun deletingARuleAsksFirstAndForgetsIt() = runBlocking {
        call("write_decision", written)
        ledger.noteFired("tool-failed", 5L)
        screen.approvals.clear()

        val said = call("delete_decision", mapOf("name" to "tool-failed"))

        val approval = screen.approvals.single()
        assertEquals("Delete rule \"tool-failed\"?", approval.first)
        assertTrue(approval.third.startsWith("---\nname: tool-failed"))
        assertTrue(store.list().isEmpty())
        assertFalse(File(tempFolder.root, "decisions/tool-failed").exists())
        assertFalse(ledger.isEnabled("tool-failed"))
        assertEquals(0, ledger.timesFired("tool-failed"))
        assertTrue(said.contains("removed"))
        assertThrows("there is no such rule any more", IllegalArgumentException::class.java) { store.read("tool-failed") }

        // The user says no: the rule stays.
        screen.approvals.clear()
        call("write_decision", written)
        screen.approves = false
        assertThrows(CapabilityRefused::class.java) { runBlocking { call("delete_decision", mapOf("name" to "tool-failed")) } }
        assertEquals(1, store.list().size)
    }

    @Test
    fun listingSaysTheKindsAndEachRuleAsItStands() = runBlocking {
        val empty = call("list_decisions")
        assertTrue(empty, empty.startsWith("Kinds of event: run_started (a run began), prompt ("))
        assertTrue(empty, empty.contains("Rules are judged by OpenRouter (test/model)."))
        assertTrue(empty, empty.contains("There are no rules yet."))

        call("write_decision", written)
        val actedAt = 1_700_043_200_000L
        ledger.noteFired("tool-failed", actedAt)
        ledger.noteRemoteCall()
        val list = call("list_decisions")
        assertTrue(list, list.contains("- tool-failed (on): Lets the user know when a tool fails.\n"))
        assertTrue(list, list.contains("  Listens for: tool_finished; when: /error|failed/i\n"))
        assertTrue(list, list.contains("  Judged by: OpenRouter (test/model)\n"))
        assertTrue(list, list.contains("  Labels: failed, fine; acts at 0.8\n"))
        assertTrue(list, list.contains("  Acts: failed=notify:Heads up|A tool failed: {event}; fine=log:nothing to see: {event}\n"))
        // In the phone's own time, as the clock on it would have it; it is the last line, trimmed.
        assertTrue(list, list.endsWith("  Last acted: ${SimpleDateFormat("yyyy-MM-dd HH:mm").format(Date(actedAt))}, 1 times"))

        val whole = call("list_decisions", mapOf("name" to "tool-failed"))
        assertTrue(whole, whole.contains("Calls to the model online today: 1 of ${DecisionEngine.DAILY_REMOTE_CALLS}"))
        assertTrue(whole, whole.contains("The rule as it stands, DECISION.md:"))
        assertTrue(whole, whole.endsWith("fine: it did what was asked."))
    }

    @Test
    fun theLastEventsAreShownAsASeesThem() = runBlocking {
        assertEquals("Nothing has happened in this conversation yet.", call("recent_events"))
        recent = listOf(
            AppEvent.ToolFinished("fetch_url", false, "[failed] Error:\n404", "chat", false),
            AppEvent.ReplyFinished("Could not fetch it.", "chat", false),
        )

        val shown = call("recent_events", mapOf("limit" to 5))

        assertEquals("- Event tool_finished, tool fetch_url, result: [failed] Error: 404\n- Event reply, the assistant answered: Could not fetch it.", shown)
    }

    @Test
    fun tryingARuleAnswersAndDoesNothing() = runBlocking {
        call("write_decision", written)

        val said = call("try_decision", mapOf("name" to "tool-failed", "text" to "[failed] Error 404"))

        assertTrue(said, said.startsWith("Label: failed, 0.91. The rule would: notify:Heads up|A tool failed: {event}. The result reports an error."))
        assertTrue(acted.isEmpty())

        // Below what the rule asks: nothing would be done.
        verdict = Verdict.Decided("failed", 0.3, "Not sure.")
        assertTrue(call("try_decision", mapOf("name" to "tool-failed", "text" to "Error")).contains("it would do nothing"))
        verdict = Verdict.None("no OpenRouter key is saved")
        assertEquals("No verdict: no OpenRouter key is saved", call("try_decision", mapOf("name" to "tool-failed", "text" to "Error")))

        // A kind the rule does not listen for is refused before any model is asked.
        assertThrows(IllegalArgumentException::class.java) { runBlocking { call("try_decision", mapOf("name" to "tool-failed", "text" to "x", "kind" to "reply")) } }
        assertTrue(acted.isEmpty())
    }

    @Test
    fun withDecisionsSwitchedOffNoToolWorks() = runBlocking {
        consent.set(Capability.DECISIONS, Consent.DENY)

        for (name in tools.all.map { it.name }) {
            val refused = assertThrows(name, CapabilityRefused::class.java) {
                runBlocking { call(name, if (name == "write_decision") written else mapOf("name" to "tool-failed")) }
            }
            assertEquals(DecisionGate.OFF, refused.message)
        }
        assertTrue(screen.approvals.isEmpty())
        assertTrue(screen.asked.isEmpty())
    }

    private companion object {
        val TEXTS = DecisionTools.Texts(
            save = "Save rule \"%s\"?",
            change = "Change rule \"%s\"?",
            delete = "Delete rule \"%s\"?",
            what = "What it does",
            listens = "Listens for",
            onlyWhen = "only when",
            sends = "Judged by",
            acts = "Acts",
            source = "Source",
        )
    }
}

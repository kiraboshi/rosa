package com.mobiinfer.demo.agent.decision

import com.mobiinfer.demo.agent.AgentJson
import com.mobiinfer.demo.agent.AppEvent
import com.mobiinfer.demo.agent.decision.DecisionStore.Action
import com.mobiinfer.demo.agent.device.FakePreferences
import com.mobiinfer.demo.agent.extend.AuditLog
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The engine over fakes, on a dispatcher of its own as it runs on the phone:
 * a classifier that answers what a test tells it to, and actions that only
 * remember. A test waits for what it expects, and holds a window open with a
 * gate where it wants to see inside one.
 */
class DecisionEngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val flow = MutableSharedFlow<AppEvent>(extraBufferCapacity = 64)

    /** Every question a model was asked: the rule, and what it was shown. */
    private val asked = CopyOnWriteArrayList<Pair<String, List<AppEvent>>>()

    private val acted = CopyOnWriteArrayList<String>()

    @Volatile
    private var verdict: (String) -> Verdict = { Verdict.Decided("failed", 0.9, "it says error") }

    /** Makes the classifier throw, for what the engine does with a fault of its own. */
    @Volatile
    private var faulty = false

    private val classifier = Classifier { rule, events ->
        check(!faulty) { "the classifier is broken" }
        asked += rule.name to events
        verdict(rule.name)
    }

    private val actions = object : DecisionEngine.Actions {
        override suspend fun notify(title: String, text: String) = "notified: $title|$text".also { acted += it }
        override suspend fun prompt(text: String) = "prompted: $text".also { acted += it }
        override suspend fun steer(text: String) = "steered: $text".also { acted += it }
        override suspend fun tool(name: String, args: Map<String, Any?>): String {
            check(name != "explode") { "boom" }
            return "tool $name $args".also { acted += it }
        }
        override fun log(text: String) {
            acted += "logged: $text"
        }
    }

    /** Windows the engine waits in, one gate to each, opened by the test. Empty means no waiting. */
    private val windows = ArrayDeque<CompletableDeferred<Unit>>()

    /** Completed when the engine has entered a window it is being held in. */
    private val entered = CompletableDeferred<Unit>()

    @Volatile
    private var clock = 1_700_000_000_000L

    @Volatile
    private var leave = true

    private val leavesAsked = AtomicInteger()

    @Volatile
    private var allowed = true

    private lateinit var scope: CoroutineScope

    private lateinit var audit: AuditLog

    private val prefs = FakePreferences()

    /** A rule that tells the user about a failed tool, as the agent's first one might be. */
    private fun watcher(
        name: String = "tool-failed",
        kind: String = AppEvent.KIND_TOOL_FINISHED,
        onPhone: Boolean = false,
        actions: Map<String, Action> = mapOf(
            "failed" to Action(Action.NOTIFY, "Heads up|A tool failed: {event}"),
            "fine" to Action(Action.LOG, "nothing to see: {event}"),
        ),
    ): DecisionStore.Rule = DecisionStore.Rule(
        name = name,
        description = "Lets the user know when a tool fails.",
        on = listOf(kind),
        filter = DecisionStore.Filter("/error|failed/i"),
        labels = listOf("failed", "fine"),
        confidence = 0.8,
        classifier = if (onPhone) DecisionStore.LOCAL else null,
        actions = actions,
        guidance = "failed: the tool reports an error.",
    )

    @Before
    fun audit() {
        audit = AuditLog(File(tempFolder.root, "decision-audit.jsonl"))
    }

    @After
    fun stop() {
        if (::scope.isInitialized) scope.cancel()
    }

    private fun ledger(on: List<String> = listOf("tool-failed")) = DecisionLedger(prefs) { "2026-12-26" }.also { ledger ->
        on.forEach { ledger.setEnabled(it, true) }
    }

    /**
     * A started engine: the rules are judged where they say, on the phone for
     * one that says so and off it for the rest. [asking] stands in for the
     * user's answer where a test wants to hold it.
     */
    private fun engine(
        rules: List<DecisionStore.Rule>,
        ledger: DecisionLedger = ledger(),
        asking: (suspend () -> Boolean)? = null,
    ): DecisionEngine {
        scope = CoroutineScope(Job() + Dispatchers.Default)
        // Nothing is kept for a subscriber that comes late, so the collector is there before a test sends.
        val collectors = flow.subscriptionCount.value + 1
        val made = DecisionEngine(
            events = flow,
            rules = { rules },
            classifier = { classifier },
            remote = { rule -> rule.classifier != DecisionStore.LOCAL },
            leave = { leavesAsked.incrementAndGet(); asking?.invoke() ?: leave },
            allowed = { allowed },
            actions = actions,
            ledger = ledger,
            audit = audit,
            scope = scope,
            now = { clock },
            wait = {
                entered.complete(Unit)
                windows.poll()?.await() ?: Unit
            },
        ).also { it.start() }
        runBlocking { withTimeout(5_000) { flow.subscriptionCount.first { it >= collectors } } }
        return made
    }

    /** Waits until the engine has done [condition], and says what it had done if it never does. */
    private suspend fun awaitUntil(condition: () -> Boolean) {
        try {
            withTimeout(5_000) { while (!condition()) delay(5) }
        } catch (e: TimeoutCancellationException) {
            throw AssertionError("the engine did not get there: asked=$asked acted=$acted audited=${audited()}", e)
        }
    }

    /** What the audit was told, oldest first. */
    private fun audited(): List<Pair<String, Map<String, Any?>>> =
        audit.read().map { AgentJson.parseObject(it) }.map { it["action"] as String to it }

    private suspend fun emit(event: AppEvent) = flow.emit(event)

    private fun failed(text: String = "[failed] Error: 404") = AppEvent.ToolFinished("fetch_url", false, text, "chat", false)

    private val started = AppEvent.RunStarted("chat", false)
    private val ended = AppEvent.RunFinished("", "chat", false)

    @Test
    fun anEventIsShownToTheRulesThatListenForItAndTheRuleActsWhenSure() = runBlocking {
        engine(listOf(watcher(), watcher("replies", AppEvent.KIND_REPLY)))
        emit(started)
        emit(failed())
        awaitUntil { audited().size == 1 }

        // The rule for replies was not asked about a tool, and nothing was shown for the run starting.
        assertEquals(listOf("tool-failed"), asked.map { it.first })
        assertEquals(1, asked.single().second.size)
        assertEquals(listOf("notified: Heads up|A tool failed: [failed] Error: 404"), acted.toList())
        val record = audited().single()
        assertEquals("decision_fired", record.first)
        assertEquals("failed", record.second["label"])
        assertEquals("notify: Heads up|A tool failed: {event}", record.second["did"])
        assertEquals("notified: Heads up|A tool failed: [failed] Error: 404", record.second["outcome"])
        assertEquals(1, ledger().timesFired("tool-failed"))
        assertEquals(1, ledger().remoteCalls())
    }

    @Test
    fun whatDoesNotMatchTheFirstCutIsNeverShownToAModel() = runBlocking {
        engine(listOf(watcher()))
        emit(AppEvent.ToolFinished("echo", true, "hi", "chat", false))
        emit(AppEvent.ToolFinished("echo", false, "[failed] Interrupted", "chat", false))
        awaitUntil { audited().size == 1 }

        // The second matches by its first cut; the first does not.
        assertEquals("[failed] Interrupted", asked.single().second.single().text)
    }

    @Test
    fun repeatsWithinTheWindowAreJudgedTogether() = runBlocking {
        val window = CompletableDeferred<Unit>()
        windows += window
        engine(listOf(watcher()))

        emit(failed("[failed] first"))
        emit(failed("[failed] second"))
        withTimeout(5_000) { entered.await() }
        assertTrue("nothing is judged before the window closes", asked.isEmpty())
        window.complete(Unit)
        awaitUntil { asked.size == 1 }

        assertEquals(listOf("[failed] first", "[failed] second"), asked.single().second.map { it.text })
        // One verdict, one action, for the two together: the notification holds what happened, the newest last.
        awaitUntil { audited().count { it.first == "decision_fired" } == 1 }
        assertEquals(listOf("notified: Heads up|A tool failed: [failed] first\n[failed] second"), acted.toList())

        // After the window an event is a question of its own.
        clock += DecisionEngine.RULE_INTERVAL_MS
        emit(failed("[failed] third"))
        awaitUntil { asked.size == 2 }
        assertEquals(1, asked[1].second.size)
    }

    @Test
    fun adjacentRunsAreNeverSentToTheClassifierTogether() = runBlocking {
        val window = CompletableDeferred<Unit>()
        windows += window
        windows += window
        engine(listOf(watcher()))
        for (id in listOf("first", "second")) {
            emit(AppEvent.ToolFinished("fetch_url", false, "[failed] $id", "chat", false, AppEvent.Trace(id, 1, 0)))
        }
        withTimeout(5_000) { entered.await() }
        window.complete(Unit)
        awaitUntil { asked.isNotEmpty() }
        assertEquals(1, asked.first().second.size)
    }

    @Test
    fun aRuleIsAskedOnceAMinute() = runBlocking {
        engine(listOf(watcher()))
        emit(failed())
        awaitUntil { acted.size == 1 }
        emit(AppEvent.ToolFinished("echo", false, "[failed] later", "chat", false))
        awaitUntil { audited().count { it.first == "decision_waited" } == 1 }

        assertEquals(1, asked.size)
        assertEquals(1, acted.size)
        val waited = audited().last { it.first == "decision_waited" }
        assertEquals("asked less than a minute ago", waited.second["why"])

        clock += DecisionEngine.RULE_INTERVAL_MS
        emit(AppEvent.ToolFinished("echo", false, "[failed] a minute on", "chat", false))
        awaitUntil { asked.size == 2 }
    }

    @Test
    fun theCallsOffThePhoneAreCappedForTheDayAndCountedWhenMade() = runBlocking {
        val ledger = ledger()
        repeat(DecisionEngine.DAILY_REMOTE_CALLS) { ledger.noteRemoteCall() }
        engine(listOf(watcher()), ledger)
        emit(failed())
        awaitUntil { audited().isNotEmpty() }

        assertTrue(asked.isEmpty())
        assertEquals("the day's calls to the model online are used up", audited().last().second["why"])
        assertEquals(DecisionEngine.DAILY_REMOTE_CALLS, ledger.remoteCalls())

        // A new day starts the count again.
        prefs.edit().putString("decision_calls_day", "2026-12-25").commit()
        emit(AppEvent.ToolFinished("echo", false, "[failed] next day", "chat", false))
        awaitUntil { asked.size == 1 }
        assertEquals(1, ledger.remoteCalls())
    }

    @Test
    fun sendingOffThePhoneTakesTheUsersLeave() = runBlocking {
        engine(listOf(watcher()))
        leave = false
        emit(failed())
        awaitUntil { audited().isNotEmpty() }

        assertTrue(asked.isEmpty())
        assertEquals(1, leavesAsked.get())
        assertEquals("decision_waited", audited().single().first)
        assertTrue(acted.isEmpty())
    }

    @Test
    fun aRuleJudgedOnThePhoneNeedsNoLeave() = runBlocking {
        engine(listOf(watcher(onPhone = true)))
        leave = false
        emit(failed())
        awaitUntil { asked.size == 1 }

        assertEquals(0, leavesAsked.get())
        assertEquals(0, ledger().remoteCalls())
    }

    @Test
    fun aRuleJudgedOnThePhoneWaitsForTheRunToEnd() = runBlocking {
        engine(listOf(watcher(onPhone = true)))

        emit(started)
        emit(failed("[failed] first"))
        emit(failed("[failed] second"))
        delay(200)
        assertTrue("the phone's model is busy while a run goes: $asked", asked.isEmpty())
        emit(ended)

        // Judged once, together, once nothing else is using the model.
        awaitUntil { acted.size == 1 }
        assertEquals(1, asked.size)
        assertEquals(listOf("[failed] first", "[failed] second"), asked.single().second.map { it.text })
    }

    @Test
    fun aRuleIsNotAskedTwiceWhileTheUserHasNotAnswered() = runBlocking {
        val answer = CompletableDeferred<Boolean>()
        engine(listOf(watcher()), asking = { answer.await() })
        emit(failed())
        awaitUntil { leavesAsked.get() == 1 }

        // A minute has not passed and the question is still open: the second event waits, not asks over it.
        emit(AppEvent.ToolFinished("echo", false, "[failed] again", "chat", false))
        awaitUntil { audited().count { it.first == "decision_waited" } == 1 }
        assertEquals(1, leavesAsked.get())
        assertEquals("asked less than a minute ago", audited().last().second["why"])

        answer.complete(true)
        awaitUntil { asked.size == 1 }
    }

    @Test
    fun aVerdictBelowTheConfidencePassesAndIsAudited() = runBlocking {
        verdict = { Verdict.Decided("failed", 0.5, "maybe an error") }
        engine(listOf(watcher()))
        emit(failed())
        awaitUntil { audited().isNotEmpty() }

        assertTrue(acted.isEmpty())
        val record = audited().single()
        assertEquals("decision_passed", record.first)
        assertEquals(0.5, record.second["confidence"])
        assertEquals("maybe an error", record.second["reason"])
    }

    @Test
    fun aLabelWithNoActionPassesAndNoVerdictIsAuditedWithWhy() = runBlocking {
        val onlyFailed = watcher(actions = mapOf("failed" to Action(Action.NOTIFY, "Heads up|A tool failed: {event}")))
        verdict = { Verdict.Decided("fine", 0.95, "all good") }
        engine(listOf(onlyFailed))
        emit(AppEvent.ToolFinished("echo", false, "error? no, fine", "chat", false))
        awaitUntil { audited().isNotEmpty() }
        assertTrue(acted.isEmpty())
        assertEquals("decision_passed", audited().single().first)
        assertEquals("fine", audited().single().second["label"])

        clock += DecisionEngine.RULE_INTERVAL_MS
        verdict = { Verdict.None("no OpenRouter key is saved") }
        emit(AppEvent.ToolFinished("echo", false, "[failed] again", "chat", false))
        awaitUntil { audited().size == 2 }
        val record = audited().last()
        assertEquals("decision_unavailable", record.first)
        assertEquals("no OpenRouter key is saved", record.second["why"])
        assertTrue(acted.isEmpty())
    }

    @Test
    fun aPromptActionRunsAndOneFromTheRulesOwnRunIsHeld() = runBlocking {
        val carryOn = watcher("carry-on", AppEvent.KIND_REPLY, actions = mapOf("failed" to Action(Action.PROMPT, "Carry on with: {event}")))
        engine(listOf(carryOn), ledger(on = listOf("carry-on")))
        emit(AppEvent.ReplyFinished("The tool errored out.", "chat", byDecision = false))
        awaitUntil { audited().size == 1 }
        assertEquals(listOf("prompted: Carry on with: The tool errored out."), acted.toList())

        // What the run the rule started produces prompts nothing more.
        clock += DecisionEngine.RULE_INTERVAL_MS
        emit(AppEvent.ReplyFinished("The error is fixed now.", "chat", byDecision = true))
        awaitUntil { audited().count { it.first == "decision_held" } == 1 }
        assertEquals(1, acted.size)
        assertEquals(2, asked.size)
    }

    @Test
    fun aSteerActionDuringARunIsTakenAndNeverFromTheRulesOwnRun() = runBlocking {
        val nudge = watcher("nudge", actions = mapOf("failed" to Action(Action.STEER, "Try another way around: {event}")))
        engine(listOf(nudge), ledger(on = listOf("nudge")))
        emit(started)
        emit(failed())
        awaitUntil { audited().size == 1 }
        assertTrue(acted.single(), acted.single().startsWith("steered: Try another way around:"))

        clock += DecisionEngine.RULE_INTERVAL_MS
        emit(AppEvent.ToolFinished("echo", false, "[failed] by a rule", "chat", byDecision = true))
        awaitUntil { audited().count { it.first == "decision_held" } == 1 }
        assertEquals(1, acted.size)
    }

    @Test
    fun aNotificationTakesItsTitleFromTheRuleAndTheLogItsReason() = runBlocking {
        val untitled = watcher(
            actions = mapOf(
                "failed" to Action(Action.NOTIFY, "Something broke: {event}"),
                "fine" to Action(Action.LOG, "was fine: {event}"),
            ),
        )
        engine(listOf(untitled))
        emit(failed())
        awaitUntil { acted.size == 1 }
        assertEquals("notified: Lets the user know when a tool fails.|Something broke: [failed] Error: 404", acted[0])

        clock += DecisionEngine.RULE_INTERVAL_MS
        verdict = { Verdict.Decided("fine", 0.99, "no error there") }
        emit(AppEvent.ToolFinished("echo", true, "failed to find nothing, so fine", "chat", false))
        awaitUntil { acted.size == 2 }
        assertEquals("logged: [tool-failed] fine: was fine: failed to find nothing, so fine", acted[1])
    }

    @Test
    fun nothingHappensForASwitchedOffRuleOrWhenTheUserSaidNever() = runBlocking {
        val switchedOff = engine(listOf(watcher()), ledger(on = emptyList()))
        emit(failed())
        delay(300)
        assertTrue(asked.isEmpty())
        switchedOff.stop()
        scope.cancel()
        // The engine that is gone gives up its place on the flow before another takes it.
        withTimeout(5_000) { flow.subscriptionCount.first { it == 0 } }

        allowed = false
        engine(listOf(watcher()))
        emit(failed())
        delay(300)
        assertTrue(asked.isEmpty())
        assertTrue(audited().isEmpty())
    }

    @Test
    fun tryingARuleJudgesAndActsNotWithoutUsingUpItsMinute() = runBlocking {
        val engine = engine(listOf(watcher()))

        val trial = engine.tryRule(watcher(), AppEvent.KIND_TOOL_FINISHED, "[failed] sample", byUser = true)
        val again = engine.tryRule(watcher(), AppEvent.KIND_TOOL_FINISHED, "[failed] again", byUser = true)
        // The agent's try needs the user's leave as any other call does; the user's own does not.
        leave = false
        val refused = engine.tryRule(watcher(), AppEvent.KIND_TOOL_FINISHED, "[failed] third", byUser = false)

        assertEquals(Action(Action.NOTIFY, "Heads up|A tool failed: {event}"), trial.action)
        assertEquals("failed", (trial.verdict as Verdict.Decided).label)
        assertEquals("[failed] sample", asked[0].second.single().text)
        assertEquals("[failed] again", asked[1].second.single().text)
        assertEquals(2, asked.size)
        assertEquals("the user has not allowed sending this off the phone", (refused.verdict as Verdict.None).why)
        assertTrue(acted.isEmpty())
        // A try is a call to a model all the same: it is written down, as one that acted on nothing.
        assertEquals(listOf("decision_tried", "decision_tried", "decision_waited"), audited().map { it.first })
        assertEquals("notify: Heads up|A tool failed: {event}", audited()[0].second["would"])
    }

    @Test
    fun anActionThatFailsIsStillRecordedAsActed() = runBlocking {
        val caller = watcher(actions = mapOf("failed" to Action(Action.TOOL, "explode", mapOf("force" to true))))
        engine(listOf(caller))
        emit(failed())
        awaitUntil { audited().isNotEmpty() }

        val record = audited().single()
        assertEquals("decision_fired", record.first)
        assertEquals("failed: boom", record.second["outcome"])
        assertEquals("tool explode {\"force\":true}", record.second["did"])
        assertEquals(1, ledger().timesFired("tool-failed"))
    }

    @Test
    fun aFaultOfTheEnginesOwnIsAuditedAndTheRestGoOn() = runBlocking {
        engine(listOf(watcher()))

        faulty = true
        emit(failed())
        awaitUntil { audited().isNotEmpty() }
        assertEquals("decision_error", audited().single().first)
        assertEquals("the classifier is broken", audited().single().second["why"])

        faulty = false
        clock += DecisionEngine.RULE_INTERVAL_MS
        emit(failed("[failed] still here"))
        awaitUntil { acted.size == 1 }
        assertEquals(1, asked.size)
    }

    @Test
    fun aSampleStandsInForAnEventOfItsKind() {
        assertEquals(AppEvent.KIND_TOOL_FINISHED, DecisionEngine.sample(AppEvent.KIND_TOOL_FINISHED, "Error").kind)
        assertEquals(" Error ", DecisionEngine.sample(AppEvent.KIND_PROMPT, " Error ").text)
        assertEquals("", DecisionEngine.sample(AppEvent.KIND_RUN_STARTED, "ignored").text)
        assertEquals(AppEvent.KIND_RUN_FINISHED, DecisionEngine.sample("something else", "Stopped").kind)
        assertFalse(DecisionEngine.sample(AppEvent.KIND_REPLY, "x").byDecision)
    }
}

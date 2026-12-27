package com.mobiinfer.demo.agent.decision

import com.mobiinfer.demo.agent.AgentJson
import com.mobiinfer.demo.agent.AppEvent
import com.mobiinfer.demo.agent.decision.DecisionStore.Action
import com.mobiinfer.demo.agent.decision.DecisionStore.Rule
import com.mobiinfer.demo.agent.extend.AuditLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

/**
 * Watches what the agent does and acts on it, as its rules say.
 *
 * Every event of the runtime is offered to the rules that are switched on
 * and listen for its kind. A rule's `when` is a first cut: what does not
 * match is never shown to a model. What does is held for [MERGE_MS], and
 * what repeats within that time is judged together, so a run that fails at
 * five tools is one question, not five.
 *
 * A rule is asked at most once a [RULE_INTERVAL_MS], and the models off the
 * phone at most [DAILY_REMOTE_CALLS] times a day. Sending what happened off
 * the phone takes the user's leave, as any capability does. Every verdict is
 * written to the audit, those that act and those that do not.
 *
 * A rule judged on the phone is not judged while a run goes: the server
 * holds one conversation, and the run is using it. What it heard is kept
 * and judged when the run ends.
 */
class DecisionEngine(
    private val events: SharedFlow<AppEvent>,
    private val rules: () -> List<Rule>,
    /** The classifier for a rule: the one it names, or whatever the settings say. */
    private val classifier: (Rule) -> Classifier,
    /** True when judging the rule sends what happened off the phone. */
    private val remote: (Rule) -> Boolean,
    /**
     * True when judging the rule can run concurrently while an agent run is active
     * (off-phone rules, or local rules backed by a Tier 1 resident CPU/Vulkan Decision model).
     * Defaults to [remote] for backwards compatibility with single-slot local inference.
     */
    private val canRunConcurrently: (Rule) -> Boolean = remote,
    /** The user's leave to send something off the phone; false when it was not given just now. */
    private val leave: suspend () -> Boolean,
    /** False when the user said never to decisions at all. */
    private val allowed: () -> Boolean,
    private val actions: Actions,
    val ledger: DecisionLedger,
    private val audit: AuditLog,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
    private val wait: suspend (Long) -> Unit = { delay(it) },
) {
    /** What a rule can make the app do. Each goes the way the agent's own tools go, the user's leave included. */
    interface Actions {
        /** Posts a notification; says what became of it. */
        suspend fun notify(title: String, text: String): String

        /** Starts a run with [text], or steers the one going. */
        suspend fun prompt(text: String): String

        /** Queues [text] for the run going; says when there is none. */
        suspend fun steer(text: String): String

        /** Calls one of the agent's tools. */
        suspend fun tool(name: String, args: Map<String, Any?>): String

        /** Writes a line to the app's log. */
        fun log(text: String)
    }

    /** What trying a rule came to. */
    class Trial(
        val verdict: Verdict,
        /** What the rule would have done; null when the verdict calls for nothing. */
        val action: Action?,
    )

    private class Batch(val events: ArrayList<AppEvent>)
    private data class BatchKey(val rule: String, val runId: String?, val conversation: String?)

    private val lock = Any()

    /** Rules with an event waiting for the window to close. */
    private val waiting = HashMap<BatchKey, Batch>()

    /** What rules judged on the phone heard while a run goes. */
    private val held = HashMap<BatchKey, ArrayList<AppEvent>>()

    private var runOpen = false
    private val lastAsked = HashMap<String, Long>()
    private var collecting: Job? = null

    /** One question of leave at a time, so two rules never ask the user together. */
    private val asking = Mutex()

    private val _lastChange = MutableStateFlow(0L)

    /** Rises whenever a verdict was made or a rule acted; a screen draws the rules again when it moves. */
    val lastChange: StateFlow<Long> = _lastChange.asStateFlow()

    /** Starts watching; nothing is judged before. The first run may begin the moment this returns, so the collector is listening by then. */
    fun start() {
        collecting = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            events.collect { event ->
                try {
                    offer(event)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    audit.record("decision_error", now(), mapOf("why" to (e.message ?: e.javaClass.simpleName)))
                }
            }
        }
    }

    fun stop() {
        collecting?.cancel()
        collecting = null
    }

    private fun offer(event: AppEvent) {
        val open = synchronized(lock) {
            if (event is AppEvent.RunStarted) {
                // A dropped terminal event must not carry deferred work into the next run.
                held.clear()
                runOpen = true
            }
            if (event is AppEvent.RunFinished) runOpen = false
            runOpen
        }
        if (allowed()) {
            for (rule in rules()) {
                if (event.kind !in rule.on || !ledger.isEnabled(rule.name)) continue
                if (rule.filter != null && !rule.filter.matches(event.text)) continue
                if (canRunConcurrently(rule) || !open) enqueue(rule, event) else hold(rule, event)
            }
        }
        if (event is AppEvent.RunFinished) release()
    }

    /** Keeps the event for [rule] for the length of the window, with any that came before it in the same one. */
    private fun enqueue(rule: Rule, event: AppEvent) {
        val key = BatchKey(rule.name, event.trace?.runId, event.conversation)
        val fresh = synchronized(lock) {
            val open = waiting[key]
            if (open != null) {
                open.events += event
                false
            } else {
                waiting[key] = Batch(arrayListOf(event))
                true
            }
        }
        if (!fresh) return
        scope.launch {
            wait(MERGE_MS)
            val events = synchronized(lock) { waiting.remove(key) }?.events ?: return@launch
            judged(rule, events)
        }
    }

    private fun hold(rule: Rule, event: AppEvent) {
        val key = BatchKey(rule.name, event.trace?.runId, event.conversation)
        synchronized(lock) { held.getOrPut(key) { arrayListOf() } += event }
    }

    /** The run ended: what was kept for the rules judged on the phone is judged now. */
    private fun release() {
        val due = synchronized(lock) {
            val taken = held.toList()
            held.clear()
            taken
        }
        for ((key, events) in due) {
            val rule = rules().firstOrNull { it.name == key.rule } ?: continue
            scope.launch {
                wait(MERGE_MS)
                judged(rule, events)
            }
        }
    }

    /**
     * A verdict for what happened, in the engine's own time. A fault on the
     * way, in a classifier, an action or a rule's file, costs that verdict
     * and is written down: nothing of it reaches the rest of the process.
     */
    private suspend fun judged(rule: Rule, events: List<AppEvent>) {
        try {
            decide(rule, events, trial = false, byUser = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            audit.record("decision_error", now(), mapOf("rule" to rule.name, "why" to (e.message ?: e.javaClass.simpleName)))
            changed()
        }
    }

    /**
     * Judges [events] for [rule], and acts unless it is a try. A try, from
     * the user's own test box or the agent's `try_decision`, asks the model
     * and does nothing about the answer.
     */
    private suspend fun decide(rule: Rule, events: List<AppEvent>, trial: Boolean, byUser: Boolean): Trial {
        val offPhone = remote(rule)
        // Both of these were true when the event was taken; either can have changed within the window.
        if (!allowed()) return waited(rule, events, "decisions are switched off for the agent")
        if (!ledger.isEnabled(rule.name)) return waited(rule, events, "the rule is switched off")
        if (offPhone && ledger.remoteCalls() >= DAILY_REMOTE_CALLS) return waited(rule, events, "the day's calls to the model online are used up")
        // The rule's minute is taken before the user is asked, so a question left unanswered is not asked over.
        if (!trial && !reserve(rule)) return waited(rule, events, "asked less than a minute ago")
        // The user's own test is their leave for that one call; the agent's has to ask like any other.
        if (offPhone && !byUser && !asking.withLock { leave() }) return waited(rule, events, "the user has not allowed sending this off the phone")
        if (offPhone) ledger.noteRemoteCall()
        val verdict = try {
            withTimeout(CLASSIFY_TIMEOUT_MS) { classifier(rule).judge(rule, events) }
        } catch (e: TimeoutCancellationException) {
            Verdict.None("the classifier took too long")
        }
        val decided = verdict as? Verdict.Decided
        val action = decided?.takeIf { it.isSureEnough(rule.confidence) }?.let { rule.actions[it.label] }
        if (decided == null) {
            note("decision_unavailable", rule, events, mapOf("why" to (verdict as Verdict.None).why))
        } else if (trial) {
            // A try is a call to a model all the same, and is written down; nothing is done about it.
            note("decision_tried", rule, events, verdictDetails(decided) + mapOf("would" to action?.let(::described)))
        } else if (action == null) {
            note("decision_passed", rule, events, verdictDetails(decided))
        } else {
            act(rule, action, events, decided)
        }
        return Trial(verdict, action)
    }

    /** The rule's minute: false when it was taken too recently; true when it may be asked, which notes that it is about to be. */
    private fun reserve(rule: Rule): Boolean = synchronized(lock) {
        val last = lastAsked[rule.name]
        if (last != null && now() - last < RULE_INTERVAL_MS) return false
        lastAsked[rule.name] = now()
        true
    }

    private suspend fun act(rule: Rule, action: Action, events: List<AppEvent>, decided: Verdict.Decided) {
        val details = verdictDetails(decided)
        // No rule keeps the agent talking to itself: what a rule's own prompt or steer produced prompts nothing.
        if ((action.kind == Action.PROMPT || action.kind == Action.STEER) && events.last().byDecision) {
            note("decision_held", rule, events, details + mapOf("why" to "it comes from a run that a rule started"))
            return
        }
        val text = events.joinToString("\n") { it.text }.take(AppEvent.MAX_TEXT)
        val outcome = try {
            when (action.kind) {
                Action.NOTIFY -> {
                    val (title, body) = action.notification(rule.description.ifBlank { rule.name })
                    actions.notify(Action.fill(title, text).take(MAX_TITLE), Action.fill(body, text).take(MAX_BODY))
                }

                Action.PROMPT -> actions.prompt(action.filled(text))
                Action.STEER -> actions.steer(action.filled(text))
                Action.TOOL -> actions.tool(action.text, action.toolArgs)
                // The reason it acted goes to the log with the text.
                else -> {
                    actions.log("[${rule.name}] ${decided.label}: ${action.filled(text)}")
                    "written to the log"
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            "failed: ${e.message ?: e.javaClass.simpleName}"
        }
        ledger.noteFired(rule.name, now())
        // "did", not "action": the line's own name is its action, as the audit writes every line.
        note("decision_fired", rule, events, details + mapOf("did" to described(action), "outcome" to outcome.take(300)))
    }

    /**
     * Judges [text] as an event of [kind] for [rule], and does nothing about
     * it: the user's test box, and the agent's `try_decision`.
     */
    suspend fun tryRule(rule: Rule, kind: String, text: String, byUser: Boolean): Trial =
        decide(rule, listOf(sample(kind, text)), trial = true, byUser = byUser)

    private fun waited(rule: Rule, events: List<AppEvent>, why: String): Trial {
        note("decision_waited", rule, events, mapOf("why" to why))
        return Trial(Verdict.None(why), null)
    }

    private fun note(action: String, rule: Rule, events: List<AppEvent>, details: Map<String, Any?>) {
        audit.record(action, now(), mapOf("rule" to rule.name, "events" to events.size, "kind" to events.last().kind) + details)
        changed()
    }

    private fun changed() {
        _lastChange.value = _lastChange.value + 1
    }

    private fun verdictDetails(decided: Verdict.Decided): Map<String, Any?> =
        mapOf("label" to decided.label, "confidence" to decided.confidence, "reason" to decided.reason.take(300))

    /** What the rule did, in a line for the audit and the screen; a tool's arguments as they are written, never more than the start of a long text. */
    private fun described(action: Action): String = when (action.kind) {
        Action.TOOL -> "tool ${action.text} ${AgentJson.write(action.toolArgs)}".take(300)
        else -> "${action.kind}: ${action.text}".take(300)
    }

    companion object {
        /** How long an event is kept for the next of its rule, to be judged together. */
        const val MERGE_MS = 2_000L

        /** The least time between two questions to a model for one rule. */
        const val RULE_INTERVAL_MS = 60_000L

        /** The most a day may ask the models off the phone, every rule together. */
        const val DAILY_REMOTE_CALLS = 200

        /** One classification is a short question; none is worth waiting longer. */
        const val CLASSIFY_TIMEOUT_MS = 45_000L

        private const val MAX_TITLE = 100
        private const val MAX_BODY = 500

        /** An event as if it had just happened, to try a rule on. */
        fun sample(kind: String, text: String): AppEvent {
            val cut = AppEvent.cut(text)
            return when (kind) {
                AppEvent.KIND_PROMPT -> AppEvent.PromptReceived(cut, null, false)
                AppEvent.KIND_REPLY -> AppEvent.ReplyFinished(cut, null, false)
                AppEvent.KIND_TOOL_CALLED -> AppEvent.ToolCalled("sample", cut, null, false)
                AppEvent.KIND_TOOL_FINISHED -> AppEvent.ToolFinished("sample", true, cut, null, false)
                AppEvent.KIND_RUN_STARTED -> AppEvent.RunStarted(null, false)
                else -> AppEvent.RunFinished(cut, null, false)
            }
        }
    }
}

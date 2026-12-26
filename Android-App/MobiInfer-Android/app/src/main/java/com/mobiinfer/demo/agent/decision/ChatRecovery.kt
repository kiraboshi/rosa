package com.mobiinfer.demo.agent.decision

import com.mobiinfer.demo.agent.AppEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** One built-in, local-only suggestion. No saved rule, transcript entry or tool invocation.
 * Observe in runtime order so success and cancellation can invalidate even a late verdict. */
internal class ChatRecovery(
    private val scope: CoroutineScope,
    private val local: Classifier,
    private val enabled: () -> Boolean,
    private val concurrent: () -> Boolean,
) {
    enum class Action { PASTE_TEXT, CHANGE_APPROACH }

    data class Suggestion(
        val conversation: String,
        val runId: String,
        val callId: String,
        val tool: String,
        val failure: AppEvent.Failure,
        val attempts: Int,
        val action: Action,
    )

    private val shown = MutableStateFlow<Suggestion?>(null)
    val suggestion = shown.asStateFlow()
    private var goal: String? = null
    private var candidate: AppEvent.ToolFinished? = null
    private var judging: Job? = null
    private val questions = mutableSetOf<String>()

    @Synchronized
    fun observe(event: AppEvent) {
        if (event is AppEvent.RunStarted) questions.clear()
        if (event.byDecision || event.conversation == null || !enabled()) {
            invalidate()
            return
        }
        when (event) {
            is AppEvent.RunStarted -> invalidate()
            is AppEvent.PromptReceived -> {
                invalidate()
                goal = event.text.take(MAX_GOAL).replace(URL, "[link]").take(MAX_GOAL)
            }
            is AppEvent.ToolCalled -> if (event.tool == "ask_user") {
                event.trace?.callId?.let(questions::add)
                invalidate()
            }
            is AppEvent.ToolFinished -> {
                event.trace?.callId?.let(questions::remove)
                if (questions.isNotEmpty() || goal == null) return
                if (candidate != null) {
                    // A successful tool or a different failure supersedes this hint.
                    if (event.consecutiveFailures < 2) invalidate()
                    return
                }
                if (event.failure !in RECOVERABLE || event.consecutiveFailures != 2 || event.trace?.callId == null) return
                candidate = event
                if (concurrent()) classify()
            }
            is AppEvent.RunFinished -> {
                if (event.outcome == AppEvent.Outcome.CANCELLED) invalidate() else classify()
                goal = null
            }
            is AppEvent.ReplyFinished -> Unit
        }
    }

    // At most one attempt per goal. A shared model can only start after RunFinished.
    private fun classify() {
        val event = candidate ?: return
        val prompt = goal ?: return
        val rule = RECOVERY_RULE
        if (judging != null) return
        judging = scope.launch {
            if (!enabled()) return@launch
            val verdict = try {
                withTimeoutOrNull(DecisionEngine.CLASSIFY_TIMEOUT_MS) {
                    local.judge(rule, listOf(AppEvent.PromptReceived("Task description: $prompt", null, false)))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A suggestion is optional, including when the local model was unloaded.
                null
            } as? Verdict.Decided ?: return@launch
            if (verdict.label !in ACTIONABLE_INTENTS || !verdict.isSureEnough(rule.confidence)) return@launch
            val action = if (event.tool == "fetch_url") Action.PASTE_TEXT else Action.CHANGE_APPROACH
            synchronized(this@ChatRecovery) {
                if (candidate !== event || !enabled()) return@synchronized
                shown.value = Suggestion(
                    event.conversation ?: return@synchronized,
                    event.trace?.runId ?: return@synchronized,
                    event.trace.callId ?: return@synchronized,
                    event.tool, event.failure ?: return@synchronized, event.consecutiveFailures, action,
                )
            }
        }
    }

    @Synchronized
    fun consume(item: Suggestion): Boolean {
        if (shown.value !== item) return false
        invalidate()
        return enabled()
    }

    @Synchronized
    fun invalidate() {
        goal = null
        candidate = null
        judging?.cancel()
        judging = null
        shown.value = null
    }

    companion object {
        const val KEY = "agent_chat_recovery"
        private const val MAX_GOAL = 320
        private val URL = Regex("""(?i)(?:https?://|www\.)\S+""")
        private val RECOVERABLE = setOf(AppEvent.Failure.TIMEOUT, AppEvent.Failure.NETWORK, AppEvent.Failure.IO)
        // Small local models can name the information-seeking intent directly
        // instead of grouping it with the other tasks under change_approach.
        private val ACTIONABLE_INTENTS = listOf("change_approach", "find_information")
        // The model decides whether help is welcome. The failed tool determines
        // which concrete next step Rosa can offer.
        private val RECOVERY_RULE = DecisionStore.Rule(
            name = "chat-recovery",
            description = "Would the user benefit from choosing an alternative way to complete their task?",
            on = listOf(AppEvent.KIND_PROMPT),
            filter = null,
            labels = ACTIONABLE_INTENTS + "none",
            confidence = 0.8,
            classifier = DecisionStore.LOCAL,
            actions = emptyMap(),
            guidance = """
                change_approach: wants help completing a task, getting information or choosing an alternative.
                none: checks status, monitors, retries, wants silence or unclear.
                Keep trying in the background -> {"label":"none","confidence":0.98}
                Find a hotel or show other options -> {"label":"change_approach","confidence":0.95}
                Just test the connection -> {"label":"none","confidence":0.95}
                Calculate the total from this spreadsheet -> {"label":"change_approach","confidence":0.99}
            """.trimIndent(),
        )
    }
}

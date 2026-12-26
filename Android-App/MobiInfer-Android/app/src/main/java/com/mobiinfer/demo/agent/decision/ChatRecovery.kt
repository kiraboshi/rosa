package com.mobiinfer.demo.agent.decision

import com.mobiinfer.demo.agent.AgentJson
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
        if (judging != null) return
        judging = scope.launch {
            if (!enabled()) return@launch
            val verdict = try {
                withTimeoutOrNull(DecisionEngine.CLASSIFY_TIMEOUT_MS) {
                    local.judge(RULE, listOf(input(event, prompt)))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A suggestion is optional, including when the local model was unloaded.
                null
            } as? Verdict.Decided ?: return@launch
            if (!verdict.isSureEnough(RULE.confidence)) return@launch
            val action = when (verdict.label) {
                "request_text" -> if (event.tool == "fetch_url") Action.PASTE_TEXT else return@launch
                "change_approach" -> Action.CHANGE_APPROACH
                else -> return@launch
            }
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

    /** Never forward the tool's raw result, arguments, identifiers or conversation. */
    private fun input(event: AppEvent.ToolFinished, goal: String): AppEvent.ToolFinished {
        val text = AgentJson.write(
            mapOf(
                "event" to "tool_failure_repeated",
                "goal" to goal,
                "failure" to event.failure?.name?.lowercase(),
                "consecutiveFailures" to event.consecutiveFailures,
                "sameTarget" to true,
            )
        )
        return AppEvent.ToolFinished(
            event.tool, false, text, null, false,
            failure = event.failure, consecutiveFailures = event.consecutiveFailures,
        )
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
        private val RULE = DecisionStore.Rule(
            name = "chat-recovery",
            description = "Suggest one helpful next step after repeated failures on the same target.",
            on = listOf(AppEvent.KIND_TOOL_FINISHED),
            filter = null,
            labels = listOf("request_text", "change_approach", "none"),
            confidence = 0.8,
            classifier = DecisionStore.LOCAL,
            actions = emptyMap(),
            guidance = "Choose request_text only if fetch_url failed and the user could paste the missing article or page. " +
                "Choose change_approach if asking for a different method would help. " +
                "Choose none for expected retries, access restrictions, unrelated failures or uncertainty.",
        )
    }
}

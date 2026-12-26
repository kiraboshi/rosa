package com.mobiinfer.demo.agent

/**
 * What the agent did, for a rule to decide about (see `agent.decision`).
 *
 * Emitted in order on [AgentRuntime.events] as a run goes. It opens with
 * [RunStarted]; every text of the user's the run takes is a [PromptReceived];
 * each reply the user is shown is a [ReplyFinished]; each tool call a
 * [ToolCalled] and a [ToolFinished]; and the last is [RunFinished], however
 * the run ended. The tokens of a reply as they arrive are not events: there
 * is one for what is finished.
 */
sealed class AppEvent(val trace: Trace? = null) {
    /** Local correlation only. Synthetic rule trials have no trace. */
    data class Trace(val runId: String, val turn: Int, val elapsedMs: Long, val callId: String? = null)

    enum class Failure { TIMEOUT, NETWORK, IO, REFUSED, INVALID, ABORTED, OTHER }
    enum class Outcome { COMPLETED, FAILED, CANCELLED }

    /** Which kind of event this is, as a rule's `on` names it. */
    abstract val kind: String

    /** What there is to judge about it, cut to [MAX_TEXT] characters. */
    abstract val text: String

    /** The conversation it belongs to. */
    abstract val conversation: String?

    /**
     * True when it comes from a run that a rule's own prompt or steer
     * started. No rule prompts or steers from such an event, so one cannot
     * keep the agent talking to itself.
     */
    abstract val byDecision: Boolean

    class RunStarted(override val conversation: String?, override val byDecision: Boolean, trace: Trace? = null) : AppEvent(trace) {
        override val kind: String get() = KIND_RUN_STARTED
        override val text: String get() = ""
    }

    class PromptReceived(override val text: String, override val conversation: String?, override val byDecision: Boolean, trace: Trace? = null) : AppEvent(trace) {
        override val kind: String get() = KIND_PROMPT
    }

    class ReplyFinished(override val text: String, override val conversation: String?, override val byDecision: Boolean, trace: Trace? = null) : AppEvent(trace) {
        override val kind: String get() = KIND_REPLY
    }

    /** [text] is the arguments as the model wrote them. */
    class ToolCalled(val tool: String, override val text: String, override val conversation: String?, override val byDecision: Boolean, trace: Trace? = null) : AppEvent(trace) {
        override val kind: String get() = KIND_TOOL_CALLED
    }

    /** [text] is the tool's result, or its error. */
    class ToolFinished(
        val tool: String,
        val ok: Boolean,
        override val text: String,
        override val conversation: String?,
        override val byDecision: Boolean,
        trace: Trace? = null,
        val failure: Failure? = if (ok) null else Failure.OTHER,
        val consecutiveFailures: Int = if (ok) 0 else 1,
        val durationMs: Long? = null,
    ) : AppEvent(trace) {
        override val kind: String get() = KIND_TOOL_FINISHED
    }

    /** [text] is why the run failed, or empty when it did not. */
    class RunFinished(
        override val text: String,
        override val conversation: String?,
        override val byDecision: Boolean,
        trace: Trace? = null,
        val outcome: Outcome = if (text.isEmpty()) Outcome.COMPLETED else Outcome.FAILED,
        val stopReason: StopReason? = null,
    ) : AppEvent(trace) {
        override val kind: String get() = KIND_RUN_FINISHED
    }

    companion object {
        const val KIND_RUN_STARTED = "run_started"
        const val KIND_PROMPT = "prompt"
        const val KIND_REPLY = "reply"
        const val KIND_TOOL_CALLED = "tool_called"
        const val KIND_TOOL_FINISHED = "tool_finished"
        const val KIND_RUN_FINISHED = "run_finished"

        /** Every kind, in the order a run has them. */
        val KINDS: List<String> = listOf(KIND_RUN_STARTED, KIND_PROMPT, KIND_REPLY, KIND_TOOL_CALLED, KIND_TOOL_FINISHED, KIND_RUN_FINISHED)

        /** The most an event holds of what it is about; a tool's result can be a whole page. */
        const val MAX_TEXT = 2_000

        /** [text] as it is kept: at most [MAX_TEXT] characters, marked when there was more. */
        fun cut(text: String): String = if (text.length <= MAX_TEXT) text else text.take(MAX_TEXT - 3) + "..."
    }
}

package com.mobiinfer.demo.agent

/**
 * Events of a run, a Kotlin port of pi-agent-core's `AgentEvent`. They are
 * emitted in order; `AgentEnd` is always the last one, including after an
 * abort or an error.
 */
sealed class AgentEvent {
    data object AgentStart : AgentEvent()

    /** Last event of the run; [messages] are the messages the run produced. */
    class AgentEnd(val messages: List<AgentMessage>) : AgentEvent()

    data object TurnStart : AgentEvent()

    /** The assistant turn completed; [toolResults] are the results of its tool calls. */
    class TurnEnd(val message: AgentMessage.Assistant, val toolResults: List<AgentMessage.ToolResult>) : AgentEvent()

    class MessageStart(val message: AgentMessage) : AgentEvent()

    /** The assistant message in progress changed; [message] is the full partial. */
    class MessageUpdate(val message: AgentMessage.Assistant, val delta: AssistantDelta) : AgentEvent()

    class MessageEnd(val message: AgentMessage) : AgentEvent()

    /** [args] is the raw JSON the model produced, before validation. */
    class ToolExecutionStart(val toolCallId: String, val toolName: String, val args: String) : AgentEvent()

    class ToolExecutionUpdate(
        val toolCallId: String,
        val toolName: String,
        val args: String,
        val partialResult: AgentToolResult,
    ) : AgentEvent()

    class ToolExecutionEnd(
        val toolCallId: String,
        val toolName: String,
        val result: AgentToolResult,
        val isError: Boolean,
    ) : AgentEvent()
}

/** Incremental pieces of the assistant turn in progress. */
sealed class AssistantDelta {
    class Thinking(val text: String) : AssistantDelta()

    class Text(val text: String) : AssistantDelta()

    /** Tool call fields as they arrive; any of them may be absent in a given delta. */
    class ToolCall(
        val index: Int,
        val id: String? = null,
        val name: String? = null,
        val arguments: String? = null,
    ) : AssistantDelta()
}

/** Everything the model needs for one assistant turn. */
class AgentLlmRequest(
    val systemPrompt: String,
    val messages: List<AgentMessage>,
    val tools: List<AgentTool>,
)

/**
 * The model behind the loop (pi-agent-core's `StreamFn`).
 *
 * Contract: never throw for model or runtime failures. Report them as an
 * [AgentMessage.Assistant] with [StopReason.ERROR] and an `errorMessage`
 * instead. Cancellation of the calling coroutine is the one exception and must
 * propagate, so the loop can turn it into an [StopReason.ABORTED] turn.
 *
 * [onDelta] is called for every incremental piece with the partial message so
 * far; it returns the finished assistant message.
 */
fun interface AgentLlmClient {
    suspend fun stream(
        request: AgentLlmRequest,
        onDelta: suspend (AssistantDelta, AgentMessage.Assistant) -> Unit,
    ): AgentMessage.Assistant
}

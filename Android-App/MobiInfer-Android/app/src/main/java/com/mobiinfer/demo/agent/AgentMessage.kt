package com.mobiinfer.demo.agent

/**
 * Message model of the agent harness, a Kotlin port of pi-agent-core's
 * `AgentMessage`. The transcript stays in this shape from the first prompt to
 * the last tool result; only the LLM client translates it to a provider's
 * format at the call boundary.
 */
sealed class AgentMessage {

    /** Pi role name, also written to the transcript ("user" / "assistant" / "toolResult"). */
    abstract val role: String
    abstract val timestamp: Long

    data class User(
        val content: List<ContentBlock> = emptyList(),
        override val timestamp: Long = System.currentTimeMillis(),
    ) : AgentMessage() {
        override val role: String get() = "user"

        /** Text parts joined with a newline; images are left out. */
        val text: String get() = content.filterIsInstance<ContentBlock.Text>().joinToString("\n") { it.text }
    }

    data class Assistant(
        val content: List<ContentBlock> = emptyList(),
        val stopReason: StopReason = StopReason.STOP,
        val errorMessage: String? = null,
        val usage: TokenUsage? = null,
        override val timestamp: Long = System.currentTimeMillis(),
        /** The model that wrote this, by name: the one on the phone or one online. */
        val model: String? = null,
        /** Something to show with the reply, such as that another model was asked first. */
        val note: String? = null,
    ) : AgentMessage() {
        override val role: String get() = "assistant"

        val text: String get() = content.filterIsInstance<ContentBlock.Text>().joinToString("") { it.text }
        val thinking: String get() = content.filterIsInstance<ContentBlock.Thinking>().joinToString("") { it.thinking }
        val toolCalls: List<ContentBlock.ToolCall> get() = content.filterIsInstance<ContentBlock.ToolCall>()
    }

    data class ToolResult(
        val toolCallId: String,
        val toolName: String,
        val content: List<ContentBlock> = emptyList(),
        val isError: Boolean = false,
        override val timestamp: Long = System.currentTimeMillis(),
    ) : AgentMessage() {
        override val role: String get() = "toolResult"

        val text: String get() = content.filterIsInstance<ContentBlock.Text>().joinToString("\n") { it.text }
    }

    companion object {
        /** A reply's [Assistant.note]: the online model was asked first and could not answer. */
        const val NOTE_FELL_BACK = "fell_back"
    }
}

enum class StopReason {
    /** The model finished its answer. */
    STOP,

    /** Generation hit the token limit. */
    LENGTH,

    /** The model asked for tools; the tool calls are in the message. */
    TOOL_USE,

    /** The model or runtime failed; see `errorMessage`. */
    ERROR,

    /** The run was stopped before the answer was complete. */
    ABORTED,
}

data class TokenUsage(
    val input: Int = 0,
    val output: Int = 0,
    val total: Int = 0,
    val cached: Int = 0,
)

sealed class ContentBlock {
    data class Text(val text: String) : ContentBlock()

    data class Thinking(val thinking: String) : ContentBlock()

    /** `arguments` is the raw JSON object the model produced, kept unmodified for the transcript. */
    data class ToolCall(val id: String, val name: String, val arguments: String) : ContentBlock()

    /** Base64 image bytes; the LLM client wraps them in the provider's image part. */
    data class Image(val data: String, val mimeType: String) : ContentBlock()
}

fun userMessage(text: String, images: List<ContentBlock.Image> = emptyList()): AgentMessage.User =
    AgentMessage.User(
        listOfNotNull(ContentBlock.Text(text).takeIf { text.isNotEmpty() }) + images
    )

fun toolResultText(text: String): List<ContentBlock> = listOf(ContentBlock.Text(text))

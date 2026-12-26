package com.mobiinfer.demo.agent

import com.mobiinfer.demo.LocalServerChatClient
import com.mobiinfer.demo.LocalServerChatClient.ChatCompletionRequest
import com.mobiinfer.demo.LocalServerChatClient.ChatMessage
import com.mobiinfer.demo.LocalServerChatClient.StreamEvent
import com.mobiinfer.demo.LocalServerChatClient.ToolCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow

/** Streams one chat completion. The app wires the engine's loopback server; tests fake it. */
fun interface ChatCompletionSource {
    fun stream(request: ChatCompletionRequest): Flow<StreamEvent>
}

/** Sampling settings, read before every model call so a settings change applies to the next turn. */
class AgentTurnOptions(
    val maxTokens: Int? = null,
    val enableThinking: Boolean? = null,
    val temperature: Float? = null,
)

/**
 * [AgentLlmClient] over the fork's own loopback server.
 *
 * Translates the transcript into OpenAI `chat/completions` messages and the
 * server's SSE events back into assistant messages. Tool calls arrive as
 * structured `tool_calls`; if the model writes them as `<tool_call>` text
 * instead (a template without tool support), they are parsed from the text.
 */
class EngineAgentLlmClient(
    private val source: ChatCompletionSource,
    private val modelId: String,
    private val options: () -> AgentTurnOptions = { AgentTurnOptions() },
) : AgentLlmClient {

    override suspend fun stream(
        request: AgentLlmRequest,
        onDelta: suspend (AssistantDelta, AgentMessage.Assistant) -> Unit,
    ): AgentMessage.Assistant {
        val turn = TurnAccumulator(toolsOffered = request.tools.isNotEmpty())
        try {
            source.stream(toChatRequest(request, modelId, options())).collect { event ->
                val delta = when (event) {
                    is StreamEvent.PrefillProgress -> null
                    is StreamEvent.ReasoningDelta -> turn.reasoning(event.text)
                    is StreamEvent.ContentDelta -> turn.content(event.text)
                    is StreamEvent.ToolCallDelta -> turn.toolCall(event)
                    is StreamEvent.Completed -> {
                        turn.complete(event)
                        null
                    }
                }
                if (delta != null) onDelta(delta, turn.snapshot())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Contract: failures are reported, not thrown. What streamed so far is kept.
            return turn.snapshot().copy(
                stopReason = StopReason.ERROR,
                errorMessage = e.message ?: e.javaClass.simpleName,
            )
        }
        return turn.finish()
    }

    /** Builds the request for one turn. Images travel as data URIs, and so does what the model reasoned, for an endpoint that needs it back. */
    internal fun toChatRequest(
        request: AgentLlmRequest,
        modelId: String,
        options: AgentTurnOptions,
    ): ChatCompletionRequest {
        val messages = ArrayList<ChatMessage>(request.messages.size + 2)
        if (request.systemPrompt.isNotBlank()) {
            messages += ChatMessage.System(request.systemPrompt)
        }
        // Pictures a tool returned, waiting to travel: the server takes them in a user turn only.
        var returned = ArrayList<String>()
        for ((index, message) in request.messages.withIndex()) {
            when (message) {
                is AgentMessage.User -> messages += ChatMessage.User(
                    text = message.text,
                    imageDataUris = message.content.filterIsInstance<ContentBlock.Image>().map(::dataUri),
                )
                is AgentMessage.Assistant -> {
                    val calls = message.toolCalls.map { ToolCall(it.id, it.name, it.arguments) }
                    val text = message.text
                    val content = text.takeIf { it.isNotEmpty() } ?: if (calls.isEmpty()) "" else null
                    messages += ChatMessage.Assistant(
                        content = content,
                        toolCalls = calls,
                        reasoningContent = message.thinking.takeIf { it.isNotEmpty() },
                    )
                }
                is AgentMessage.ToolResult -> {
                    messages += ChatMessage.Tool(
                        toolCallId = message.toolCallId,
                        content = message.text.ifEmpty { "(no output)" },
                        name = message.toolName,
                    )
                    returned.addAll(message.content.filterIsInstance<ContentBlock.Image>().map(::dataUri))
                }
            }
            // Tool results answer the calls that made them, one and all, before anything else is said.
            if (returned.isNotEmpty() && request.messages.getOrNull(index + 1) !is AgentMessage.ToolResult) {
                messages += ChatMessage.User(text = IMAGES_NOTE, imageDataUris = returned)
                returned = ArrayList()
            }
        }
        return ChatCompletionRequest(
            model = modelId,
            messages = messages,
            maxTokens = options.maxTokens,
            enableThinking = options.enableThinking,
            toolsRawJson = JsonSchema.toolDefinitionsJson(request.tools).takeIf { request.tools.isNotEmpty() },
            sampling = LocalServerChatClient.SamplingOptions(temperature = options.temperature),
            includeUsage = true,
            mobiProgress = true,
        )
    }

    private fun dataUri(image: ContentBlock.Image): String = "data:${image.mimeType};base64,${image.data}"

    /** Said with the pictures, so the model knows where they came from. */
    private companion object {
        const val IMAGES_NOTE = "[The pictures above came back from the tools the assistant called.]"
    }
}

/** Accumulates one streamed turn; every delta leaves it ready to be snapshotted. */
internal class TurnAccumulator(private val toolsOffered: Boolean) {
    private class PartialCall(var id: String, var name: String) {
        val arguments = StringBuilder()
    }

    private val reasoning = StringBuilder()
    private val text = StringBuilder()
    private val calls = LinkedHashMap<Int, PartialCall>()
    private var completed: StreamEvent.Completed? = null

    fun reasoning(delta: String): AssistantDelta? {
        if (delta.isEmpty()) return null
        reasoning.append(delta)
        return AssistantDelta.Thinking(delta)
    }

    fun content(delta: String): AssistantDelta? {
        if (delta.isEmpty()) return null
        text.append(delta)
        return AssistantDelta.Text(delta)
    }

    fun toolCall(event: StreamEvent.ToolCallDelta): AssistantDelta? {
        val call = calls.getOrPut(event.index) { PartialCall("", "") }
        event.id?.takeIf { it.isNotEmpty() }?.let { call.id = it }
        event.name?.takeIf { it.isNotEmpty() }?.let { call.name = it }
        event.argumentsDelta?.let { call.arguments.append(it) }
        return AssistantDelta.ToolCall(event.index, event.id, event.name, event.argumentsDelta)
    }

    fun complete(event: StreamEvent.Completed) {
        completed = event
    }

    fun snapshot(): AgentMessage.Assistant = AgentMessage.Assistant(
        content = contentBlocks(structuredCalls()),
        usage = completed?.usage?.let {
            TokenUsage(it.promptTokens, it.completionTokens, it.totalTokens, it.cachedTokens)
        },
        model = completed?.model,
        note = completed?.note,
    )

    fun finish(): AgentMessage.Assistant {
        val structured = structuredCalls()
        var blocks = contentBlocks(structured)
        val stopReason = when (completed?.finishReason) {
            "tool_calls", "function_call" -> StopReason.TOOL_USE
            "length" -> StopReason.LENGTH
            else -> if (structured.isNotEmpty()) StopReason.TOOL_USE else StopReason.STOP
        }
        // A template without tool support leaves the call in the text.
        if (structured.isEmpty() && toolsOffered && stopReason != StopReason.LENGTH) {
            val parsed = ToolCallTextParser.parse(text.toString())
            if (parsed.calls.isNotEmpty()) {
                blocks = buildList {
                    if (reasoning.isNotEmpty()) add(ContentBlock.Thinking(reasoning.toString()))
                    if (parsed.remainingText.isNotEmpty()) add(ContentBlock.Text(parsed.remainingText))
                    addAll(parsed.calls)
                }
                return snapshot().copy(content = blocks, stopReason = StopReason.TOOL_USE)
            }
        }
        return snapshot().copy(content = blocks, stopReason = stopReason)
    }

    /** The server's final list wins over what was accumulated from the deltas. */
    private fun structuredCalls(): List<ContentBlock.ToolCall> {
        val final = completed?.toolCalls
        if (final != null) {
            return final.map { ContentBlock.ToolCall(it.id, it.name, it.arguments) }
        }
        return calls.entries.sortedBy { it.key }.map { (index, call) ->
            ContentBlock.ToolCall(call.id.ifEmpty { "call_$index" }, call.name, call.arguments.toString())
        }
    }

    private fun contentBlocks(toolCalls: List<ContentBlock.ToolCall>): List<ContentBlock> = buildList {
        if (reasoning.isNotEmpty()) add(ContentBlock.Thinking(reasoning.toString()))
        if (text.isNotEmpty()) add(ContentBlock.Text(text.toString()))
        addAll(toolCalls)
    }
}

/**
 * Reads Qwen/Hermes style `<tool_call>{"name":…,"arguments":{…}}</tool_call>`
 * blocks out of a reply. All blocks must parse or nothing is converted, so a
 * half-written call stays visible to the model as its own text.
 */
object ToolCallTextParser {
    private val BLOCK = Regex("""<tool_call>\s*(\{.*?\})\s*</tool_call>""", setOf(RegexOption.DOT_MATCHES_ALL))

    class Parsed(val remainingText: String, val calls: List<ContentBlock.ToolCall>)

    fun parse(text: String): Parsed {
        val matches = BLOCK.findAll(text).toList()
        if (matches.isEmpty()) return Parsed(text, emptyList())
        val calls = ArrayList<ContentBlock.ToolCall>(matches.size)
        for (match in matches) {
            val body = try {
                AgentJson.parseObject(match.groupValues[1])
            } catch (_: IllegalArgumentException) {
                return Parsed(text, emptyList())
            }
            val name = body["name"] as? String ?: return Parsed(text, emptyList())
            val arguments = when (val raw = body["arguments"]) {
                is Map<*, *> -> raw.entries.associate { (key, value) -> key.toString() to value }
                is String -> try {
                    AgentJson.parseObject(raw)
                } catch (_: IllegalArgumentException) {
                    return Parsed(text, emptyList())
                }
                else -> emptyMap()
            }
            calls += ContentBlock.ToolCall("call_text_${calls.size}", name, AgentJson.write(arguments))
        }
        val remaining = BLOCK.replace(text) { "" }.trim()
        return Parsed(remaining, calls)
    }
}

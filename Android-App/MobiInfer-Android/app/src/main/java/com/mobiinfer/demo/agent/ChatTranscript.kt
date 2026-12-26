package com.mobiinfer.demo.agent

import com.mobiinfer.demo.ChatMessage
import com.mobiinfer.demo.ServerFirstChatBridge
import com.mobiinfer.demo.imagegen.ImageTool

/**
 * The chat list as the agent sees it: earlier plain turns and earlier runs
 * alike. The list is the one record of the conversation, so the model is
 * never shown a past that differs from what is on screen.
 */
internal object ChatTranscript {

    /**
     * Turns the conversation as shown into agent messages. Tool cards
     * re-form the calls and their results, so the model meets its own earlier
     * work again. A turn without text (a bare picture) is left out together
     * with its answer: nothing of it can be shown here.
     */
    fun toAgentMessages(messages: List<ChatMessage>): List<AgentMessage> {
        val out = ArrayList<AgentMessage>(messages.size)
        // The assistant text under consideration plus the tool calls that follow it.
        var pending: AgentMessage.Assistant? = null
        val pendingResults = ArrayList<AgentMessage.ToolResult>()
        var skipAnswer = false

        fun flush() {
            val assistant = pending ?: return
            out += if (assistant.toolCalls.isEmpty()) assistant else assistant.copy(stopReason = StopReason.TOOL_USE)
            out += pendingResults
            pendingResults.clear()
            pending = null
        }

        for (message in messages) {
            when (message) {
                is ChatMessage.UserMessage -> {
                    flush()
                    val text = message.text.trim()
                    skipAnswer = message.excludeFromHistory || text.isEmpty()
                    if (!skipAnswer) out += userMessage(text)
                }
                is ChatMessage.AiMessage -> {
                    if (skipAnswer || message.isLoadingPlaceholder) continue
                    val text = ServerFirstChatBridge.stripThinkBlock(ImageTool.strip(message.text)).trim()
                    if (text.isEmpty()) continue
                    flush()
                    pending = AgentMessage.Assistant(listOf(ContentBlock.Text(text)))
                }
                is ChatMessage.ToolCall -> {
                    if (skipAnswer) continue
                    val call = ContentBlock.ToolCall(message.callId, message.name, message.arguments.ifBlank { "{}" })
                    val previous = pending ?: AgentMessage.Assistant().also { pending = it }
                    pending = previous.copy(content = previous.content + call)
                    pendingResults += AgentMessage.ToolResult(
                        message.callId,
                        message.name,
                        toolResultText(message.result ?: "(no result)"),
                        message.isError,
                    )
                }
                is ChatMessage.ImageResult, is ChatMessage.WelcomeCard, is ChatMessage.ModelDownloadPrompt -> Unit
            }
        }
        flush()
        return out
    }
}

package com.mobiinfer.demo.agent.online

import com.mobiinfer.demo.LocalServerChatClient.ChatCompletionRequest
import com.mobiinfer.demo.LocalServerChatClient.StreamEvent
import com.mobiinfer.demo.ServerFirstChatBridge
import com.mobiinfer.demo.agent.AgentMessage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * One turn of plain chat answered through the router, in the text form the
 * chat's stream expects: reasoning inside `<think>` tags, as the phone's own
 * server sends it. Says which model answered once the turn has ended.
 */
class OnlineTurn(
    private val source: RoutedChatCompletionSource,
    private val conversationId: String,
) {
    /** The model that wrote the answer, by name; set when the turn ends. */
    var model: String? = null
        private set

    /** The online model could not answer, and the phone did. */
    var fellBack: Boolean = false
        private set

    fun stream(request: ChatCompletionRequest): Flow<String> = flow {
        val formatter = ServerFirstChatBridge.StreamChunkFormatter()
        source.streamFor(conversationId, request).collect { event ->
            val text = when (event) {
                is StreamEvent.ReasoningDelta -> formatter.onReasoningDelta(event.text)
                is StreamEvent.ContentDelta -> formatter.onContentDelta(event.text)
                is StreamEvent.Completed -> {
                    model = event.model
                    fellBack = event.note == AgentMessage.NOTE_FELL_BACK
                    // Plain chat offers no tools online, so a structured call is not expected; text is left as it came.
                    formatter.onCompleted(emptyList())
                }
                is StreamEvent.PrefillProgress, is StreamEvent.ToolCallDelta -> ""
            }
            if (text.isNotEmpty()) emit(text)
        }
    }
}

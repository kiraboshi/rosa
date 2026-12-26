package com.mobiinfer.demo.agent

import com.mobiinfer.demo.agent.ui.UiPanel
import java.util.IdentityHashMap

/** How a tool call stands on screen. */
enum class ToolCallState { RUNNING, FINISHED }

/**
 * One thing a run put on screen, in order. [key] is fixed for the life of the
 * run and never reused, so each item maps to exactly one chat bubble however
 * often the screen is rebuilt.
 */
sealed class RunItem {
    abstract val key: Int

    /** A prompt of the run: the one that started it, or one the user typed while it was going. */
    data class Prompt(override val key: Int, val message: AgentMessage.User, val queued: Boolean) : RunItem()

    /**
     * One assistant turn of the model, streaming or complete. [status] is a
     * line shown with it that the model did not say, such as why the run went
     * on after an error.
     */
    data class Reply(
        override val key: Int,
        val message: AgentMessage.Assistant,
        val streaming: Boolean,
        val status: String? = null,
    ) : RunItem()

    data class ToolCall(
        override val key: Int,
        val callId: String,
        val name: String,
        /** The JSON the model sent, as written. */
        val arguments: String,
        val state: ToolCallState,
        /** The result's text when finished, or a partial one while running. */
        val result: String?,
        val isError: Boolean,
        /** The panel the call showed, when it showed one. */
        val ui: UiPanel? = null,
    ) : RunItem()
}

/** The run as it stands: enough to draw it, and to draw it again after a screen rebuild. */
data class RunSnapshot(
    /** The conversation the run belongs to; a screen showing another one leaves it alone. */
    val sessionId: String?,
    val items: List<RunItem>,
    val finished: Boolean,
    val failure: String? = null,
)

/**
 * Folds the events of a run into [RunItem]s. Pure and synchronized, because
 * the loop emits from whatever thread the model call or a tool runs on.
 *
 * [AgentEvent.AgentEnd] does not close the projection: the runtime may carry
 * straight on with text that arrived as the last turn closed, and only the
 * runtime knows when the run is over for good ([finish]).
 */
internal class RunProjection(private val sessionId: String?) {

    private val items = ArrayList<RunItem>()
    private val keyByQueuedPrompt = IdentityHashMap<AgentMessage.User, Int>()
    private val keyByCallId = HashMap<String, Int>()
    private var nextKey = 1
    private var streamingReply: Int? = null
    private var finished = false
    private var failure: String? = null
    private var statusForNextReply: String? = null

    fun snapshot(): RunSnapshot = synchronized(this) { RunSnapshot(sessionId, items.toList(), finished, failure) }

    /** Shows a steering message at once, as waiting; the loop reports it when it picks it up. */
    fun queue(message: AgentMessage.User) = synchronized(this) {
        val key = nextKey++
        keyByQueuedPrompt[message] = key
        items += RunItem.Prompt(key, message, queued = true)
    }

    /** Shows [status] with the model's next reply, such as why the conversation was compacted. */
    fun announceNextReply(status: String) = synchronized(this) { statusForNextReply = status }

    /**
     * The run carries on past the error its last reply ended with: on screen
     * that reply becomes only the line saying so.
     */
    fun softenLastError(status: String) = synchronized(this) {
        val index = items.indexOfLast { it is RunItem.Reply }
        if (index >= 0) {
            val reply = items[index] as RunItem.Reply
            if (reply.message.stopReason == StopReason.ERROR) {
                items[index] = reply.copy(message = AgentMessage.Assistant(stopReason = StopReason.STOP), status = status)
            }
        }
    }

    fun apply(event: AgentEvent) = synchronized(this) {
        if (finished) return@synchronized
        when (event) {
            is AgentEvent.MessageStart -> when (val message = event.message) {
                is AgentMessage.User -> admit(message)
                is AgentMessage.Assistant -> {
                    streamingReply = nextKey++
                    items += RunItem.Reply(streamingReply!!, message, streaming = true, status = statusForNextReply)
                    statusForNextReply = null
                }
                is AgentMessage.ToolResult -> recordResult(message)
            }
            is AgentEvent.MessageUpdate -> update(streamingReply) { reply ->
                (reply as RunItem.Reply).copy(message = event.message)
            }
            is AgentEvent.MessageEnd -> when (val message = event.message) {
                is AgentMessage.User -> {
                    // On screen since its start; ending it only clears the waiting mark.
                    val index = items.indexOfLast { it is RunItem.Prompt && it.message === message }
                    val prompt = items.getOrNull(index) as? RunItem.Prompt
                    when {
                        prompt == null -> admit(message)
                        prompt.queued -> items[index] = prompt.copy(queued = false)
                    }
                }
                is AgentMessage.Assistant -> {
                    val key = streamingReply
                    if (key != null) {
                        streamingReply = null
                        // A reply that failed before any token keeps its error as the message.
                        update(key) { (it as RunItem.Reply).copy(message = message, streaming = false) }
                    } else {
                        items += RunItem.Reply(nextKey++, message, streaming = false, status = statusForNextReply)
                        statusForNextReply = null
                    }
                }
                is AgentMessage.ToolResult -> recordResult(message)
            }
            is AgentEvent.ToolExecutionStart -> {
                val key = keyByCallId.getOrPut(event.toolCallId) { nextKey++ }
                put(RunItem.ToolCall(key, event.toolCallId, event.toolName, event.args, ToolCallState.RUNNING, null, isError = false))
            }
            is AgentEvent.ToolExecutionUpdate -> keyByCallId[event.toolCallId]?.let { key ->
                update(key) { call -> (call as RunItem.ToolCall).copy(result = event.partialResult.text) }
            }
            is AgentEvent.ToolExecutionEnd -> keyByCallId[event.toolCallId]?.let { key ->
                update(key) { call ->
                    val shown = call as RunItem.ToolCall
                    // The panel rides beside the text, for the screen; the model reads only the text.
                    shown.copy(
                        state = ToolCallState.FINISHED,
                        result = event.result.text,
                        isError = event.isError,
                        ui = event.result.details as? UiPanel ?: shown.ui,
                    )
                }
            }
            AgentEvent.AgentStart, AgentEvent.TurnStart, is AgentEvent.TurnEnd, is AgentEvent.AgentEnd -> Unit
        }
    }

    /** Closes the run: nothing is left marked as running or streaming. */
    fun finish(error: String? = null) = synchronized(this) {
        if (finished) return@synchronized
        finished = true
        failure = error ?: failure
        for (i in items.indices) {
            items[i] = when (val item = items[i]) {
                is RunItem.Reply -> if (item.streaming) item.copy(streaming = false) else item
                is RunItem.ToolCall -> if (item.state == ToolCallState.RUNNING) {
                    item.copy(state = ToolCallState.FINISHED, result = item.result ?: "Interrupted", isError = true)
                } else item
                is RunItem.Prompt -> item.copy(queued = false)
            }
        }
    }

    private fun admit(message: AgentMessage.User) {
        val queuedKey = keyByQueuedPrompt.remove(message)
        if (queuedKey != null) {
            update(queuedKey) { (it as RunItem.Prompt).copy(message = message, queued = false) }
        } else {
            items += RunItem.Prompt(nextKey++, message, queued = false)
        }
    }

    private fun recordResult(result: AgentMessage.ToolResult) {
        val key = keyByCallId[result.toolCallId] ?: return
        update(key) { call ->
            (call as RunItem.ToolCall).copy(state = ToolCallState.FINISHED, result = result.text, isError = result.isError)
        }
    }

    private fun put(item: RunItem) {
        val index = items.indexOfFirst { it.key == item.key }
        if (index >= 0) items[index] = item else items += item
    }

    private inline fun update(key: Int?, change: (RunItem) -> RunItem) {
        if (key == null) return
        val index = items.indexOfFirst { it.key == key }
        if (index >= 0) items[index] = change(items[index])
    }
}

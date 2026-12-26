package com.mobiinfer.demo.agent

import com.mobiinfer.demo.ChatMessage
import com.mobiinfer.demo.ServerFirstChatBridge
import com.mobiinfer.demo.imagegen.ImageTool

/**
 * What the assistant's floating panel says, as plain lines: the run as it
 * stands, else the last exchanges of the thread. Pure, so it can be tested;
 * the panel paints the kinds.
 */
internal object AssistantScript {

    enum class Kind { PROMPT, REPLY, TOOL, ERROR }

    data class Line(val text: String, val kind: Kind)

    /** Notes the panel writes itself, such as why a reply carries on after an error. */
    class Labels(val stopped: String, val failed: String)

    /** How the assistant is doing, for the panel's one-line status. */
    enum class Phase { THINKING, ANSWERING, WORKING, TOOL, BUSY, IDLE }

    private const val RESULT_PREVIEW = 120

    /** The run's items in order. A reply's reasoning is left out. */
    fun run(snapshot: RunSnapshot, labels: Labels): List<Line> {
        val out = ArrayList<Line>()
        for (item in snapshot.items) {
            when (item) {
                is RunItem.Prompt -> out += Line(item.message.text, Kind.PROMPT)
                is RunItem.Reply -> {
                    val text = reply(item.message.text)
                    if (text.isNotEmpty()) out += Line(text, Kind.REPLY)
                    val failed = item.message.stopReason == StopReason.ERROR
                    val status = item.status ?: when (item.message.stopReason) {
                        StopReason.ERROR -> labels.failed.format(item.message.errorMessage.orEmpty())
                        StopReason.ABORTED -> labels.stopped
                        else -> null
                    }
                    if (status != null) out += Line(status, if (failed) Kind.ERROR else Kind.REPLY)
                }
                is RunItem.ToolCall -> {
                    val mark = when (item.state) {
                        ToolCallState.RUNNING -> "›"
                        ToolCallState.FINISHED -> if (item.isError) "✕" else "✓"
                    }
                    var text = "$mark ${item.name}"
                    val result = item.result?.trim().orEmpty()
                    when {
                        item.state == ToolCallState.RUNNING -> text += "…"
                        result.isNotEmpty() -> text += " — " + preview(result)
                    }
                    out += Line(text, if (item.isError) Kind.ERROR else Kind.TOOL)
                }
            }
        }
        return out
    }

    /**
     * The last exchanges of the saved thread, newest last and at most about
     * [maxChars]. When earlier messages are left out, [more] says so and the
     * tail begins with a question rather than halfway through an answer.
     */
    fun history(messages: List<ChatMessage>, maxChars: Int, more: String): List<Line> {
        val tail = ArrayList<Line>()
        var used = 0
        var cut = false
        for (message in messages.asReversed()) {
            val line = when (message) {
                is ChatMessage.UserMessage ->
                    message.text.trim().takeIf { it.isNotEmpty() && !message.excludeFromHistory }?.let { Line(it, Kind.PROMPT) }
                is ChatMessage.AiMessage -> reply(message.text).takeIf { it.isNotEmpty() }?.let { Line(it, Kind.REPLY) }
                else -> null
            } ?: continue
            // A long turn is shortened to what is left rather than refused outright.
            val remaining = maxChars - used
            if (remaining <= 0 && tail.isNotEmpty()) {
                cut = true
                break
            }
            val text = line.text.take(remaining)
            tail += line.copy(text = text)
            used += text.length
        }
        val lines = tail.asReversed()
        if (!cut) return lines
        val firstQuestion = lines.indexOfFirst { it.kind == Kind.PROMPT }
        val kept = if (firstQuestion >= 0) lines.drop(firstQuestion) else lines
        return if (kept.isEmpty()) emptyList() else listOf(Line(more, Kind.TOOL)) + kept
    }

    fun phase(snapshot: RunSnapshot?, thread: String?): Phase {
        if (snapshot == null || snapshot.finished) return Phase.IDLE
        // A run of another conversation: the assistant cannot take anything meanwhile.
        if (thread == null || snapshot.sessionId != thread) return Phase.BUSY
        return when (val last = snapshot.items.lastOrNull()) {
            is RunItem.ToolCall -> if (last.state == ToolCallState.RUNNING) Phase.TOOL else Phase.WORKING
            is RunItem.Reply ->
                if (!last.streaming) Phase.WORKING
                else if (reply(last.message.text).isEmpty()) Phase.THINKING else Phase.ANSWERING
            is RunItem.Prompt, null -> Phase.WORKING
        }
    }

    private fun reply(text: String): String =
        ServerFirstChatBridge.stripThinkBlock(ImageTool.strip(text)).trim()

    private fun preview(text: String): String =
        if (text.length <= RESULT_PREVIEW) text else text.take(RESULT_PREVIEW).trimEnd() + "…"
}

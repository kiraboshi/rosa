package com.mobiinfer.demo.agent

import com.mobiinfer.demo.ChatMessage

/**
 * Applies run snapshots to a chat list.
 *
 * Remembers which chat message stands for which run item, so a reply keeps
 * its bubble while it streams, and a screen rebuilt while a run is going
 * draws the run again without doubling what it had already saved.
 */
internal class AgentRunRenderer(private val labels: Labels) {

    /** Status lines for a reply, in the user's language; asked for when a reply needs one. */
    class Labels(val stopped: () -> String, val failed: (String) -> String, val fellBack: () -> String) {
        /** The words for a note a reply carries; null for a note there are no words for. */
        fun note(code: String): String? = when (code) {
            AgentMessage.NOTE_FELL_BACK -> fellBack()
            else -> null
        }
    }

    class Change(
        /** Items were added, removed or changed state: the list needs a full diff. */
        val structureChanged: Boolean,
        /** Replies still streaming; the last of them takes the streaming text. */
        val streamingIds: List<Long>,
        /** Chat id and new text of replies that only grew: cheap in-place updates. */
        val movedText: List<Pair<Long, String>>,
        /** Set when the run ended; the reason if it failed. */
        val finished: Boolean,
        val failure: String? = null,
        /** Where in the list the run was drawn from, when its structure changed. */
        val start: Int = -1,
        /** True when the run was drawn as one the list already held. */
        val listed: Boolean = false,
    )

    private var base: Int? = null
    private val chatIds = HashMap<Int, Long>()
    private var rendered: List<RunItem>? = null

    private val nothing = Change(structureChanged = false, streamingIds = emptyList(), movedText = emptyList(), finished = false)

    /** Forgets the run: after a switch of conversation, or once one has been drawn to its end. */
    fun reset() {
        base = null
        chatIds.clear()
        rendered = null
    }

    /**
     * Brings [messages] in line with [snapshot].
     *
     * [promptAlreadyListed] says the chat list already holds the run's prompt
     * (the screen saved it, or added it before a model load); its saved items
     * are then replaced from here on.
     *
     * A finished run that was never drawn here is left alone, for the list
     * already holds it as saved, unless [endedUnseen] says it ended while no
     * screen was drawing: then what follows the prompt can only be a stale
     * copy, and the run is drawn as it ended.
     */
    fun render(
        messages: MutableList<ChatMessage>,
        snapshot: RunSnapshot,
        promptAlreadyListed: Boolean,
        nextId: () -> Long,
        endedUnseen: Boolean = false,
    ): Change {
        if (snapshot.finished && rendered == null && !endedUnseen) return nothing
        val items = snapshot.items.filterNot { it.isAnEmptyAbortedReply() }
        val previous = rendered
        // While the run goes on, its latest reply counts as still being written:
        // the bubble keeps its Stop button while a tool runs or a turn is prepared.
        val lastReplyAt = items.indexOfLast { it is RunItem.Reply }.takeIf { !snapshot.finished } ?: -1
        if (previous != null && sameStructure(previous, items)) {
            rendered = items
            val moved = ArrayList<Pair<Long, String>>()
            for (i in items.indices) {
                val item = items[i]
                if (item is RunItem.Reply && item.message != (previous[i] as RunItem.Reply).message) {
                    val id = chatIds.getValue(item.key)
                    val index = messages.indexOfFirst { it.id == id }
                    if (index >= 0) messages[index] = chatItem(item, id, stillWorking = i == lastReplyAt)
                    moved += id to displayText(item.message, item.streaming)
                }
            }
            return Change(false, streamingIds(items), moved, snapshot.finished, snapshot.failure)
        }
        val start = base ?: firstSightBase(messages, items, promptAlreadyListed).also { base = it }
        while (messages.size > start) messages.removeAt(messages.size - 1)
        for ((index, item) in items.withIndex()) {
            val id = chatIds.getOrPut(item.key, nextId)
            messages += chatItem(item, id, stillWorking = index == lastReplyAt)
        }
        rendered = items
        return Change(true, streamingIds(items), emptyList(), snapshot.finished, snapshot.failure, start, promptAlreadyListed)
    }

    /**
     * Where the run's own drawing starts in [messages], for a screen that
     * finds the run going, or ended with no screen having drawn its end.
     *
     * The list was saved while the run went on, or had the prompt added
     * before a model load: from the run's prompt on, everything in it is an
     * earlier state of the run's items, and nothing else. That start is
     * found by walking the list and the items together, from the first
     * place the prompt's words appear: a prompt or a tool call has to be
     * the very same, a reply may be unfinished, and the empty bubble of a
     * turn aborted before it said a word may be there though the run has
     * dropped it. The earliest place that holds is the start, so a prompt
     * steered in while the run went on, the same words or others, is part
     * of the run and not the start of another copy of it.
     *
     * The ids the run's items had are kept, so nothing of the run is renumbered.
     */
    private fun firstSightBase(messages: List<ChatMessage>, items: List<RunItem>, promptAlreadyListed: Boolean): Int {
        if (!promptAlreadyListed) return messages.size
        val prompt = items.firstOrNull() as? RunItem.Prompt ?: return messages.size
        val words = prompt.message.text.trim()
        for (start in messages.indices) {
            if ((messages[start] as? ChatMessage.UserMessage)?.text?.trim() != words) continue
            val ids = HashMap<Int, Long>()
            if (linesUp(messages, start, items, ids)) {
                for ((key, id) in ids) chatIds[key] = id
                return start
            }
        }
        return messages.size
    }

    /**
     * True when what follows [start] is made of the run's [items], in order
     * and with none left over; the id each of them had goes into [ids].
     */
    private fun linesUp(messages: List<ChatMessage>, start: Int, items: List<RunItem>, ids: MutableMap<Int, Long>): Boolean {
        var at = 0
        for (index in start until messages.size) {
            val saved = messages[index]
            val item = items.getOrNull(at)
            val key = when {
                saved is ChatMessage.UserMessage && item is RunItem.Prompt && saved.text.trim() == item.message.text.trim() -> item.key
                saved is ChatMessage.ToolCall && item is RunItem.ToolCall && saved.callId == item.callId -> item.key
                saved is ChatMessage.AiMessage && item is RunItem.Reply -> item.key
                // A turn aborted before it said a word is left out of the run; its empty bubble is left out here.
                saved is ChatMessage.AiMessage && saved.text.isBlank() -> null
                else -> return false
            }
            if (key != null) {
                ids[key] = saved.id
                at++
            }
        }
        return true
    }

    private fun chatItem(item: RunItem, id: Long, stillWorking: Boolean = false): ChatMessage = when (item) {
        is RunItem.Prompt -> ChatMessage.UserMessage(id = id, text = item.message.text, isPrefilling = item.queued)
        is RunItem.ToolCall -> ChatMessage.ToolCall(
            id = id,
            callId = item.callId,
            name = item.name,
            arguments = item.arguments,
            isRunning = item.state == ToolCallState.RUNNING,
            isError = item.isError,
            result = item.result,
            ui = item.ui,
        )
        is RunItem.Reply -> ChatMessage.AiMessage(
            id = id,
            text = displayText(item.message, item.streaming),
            isGenerating = item.streaming || stillWorking,
            // The model's own error, the run's stop, or a note about what happened around it.
            status = item.status ?: when (item.message.stopReason) {
                StopReason.ERROR -> item.message.errorMessage
                StopReason.ABORTED -> labels.stopped()
                else -> item.message.note?.let { labels.note(it) }
            },
            model = item.message.model,
        )
    }

    /** An aborted turn that said nothing: no words, no reasoning, no call. */
    private fun RunItem.isAnEmptyAbortedReply() =
        this is RunItem.Reply && message.stopReason == StopReason.ABORTED &&
            message.text.isBlank() && message.thinking.isBlank() && message.toolCalls.isEmpty()

    private fun streamingIds(items: List<RunItem>): List<Long> =
        items.filter { it is RunItem.Reply && it.streaming }.map { chatIds.getValue(it.key) }

    /** The reply in the stream's own format: an open `<think>` while reasoning is still coming. */
    private fun displayText(message: AgentMessage.Assistant, streaming: Boolean): String {
        val thinking = message.thinking
        if (thinking.isEmpty()) return message.text
        return if (message.text.isEmpty() && streaming) "<think>\n$thinking" else "<think>\n$thinking\n</think>\n" + message.text
    }

    private fun sameStructure(a: List<RunItem>, b: List<RunItem>): Boolean =
        a.size == b.size && a.indices.all { i ->
            val x = a[i]
            val y = b[i]
            if (x is RunItem.Reply && y is RunItem.Reply) x.key == y.key && x.streaming == y.streaming else x == y
        }
}

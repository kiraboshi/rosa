package com.mobiinfer.demo.agent

import com.mobiinfer.demo.DocumentTextExtractor
import kotlinx.coroutines.CancellationException

/**
 * Keeps what the model sees small enough for the phone, after pi-coding-agent's
 * compaction: when the next turn would not fit in the context window, the
 * older part of the conversation gives way to a summary the model writes.
 *
 * The chat and the transcript keep every message; only the model's own view
 * shrinks. Nothing is cut inside a turn: the kept part always starts with a
 * user message, so a tool call is never separated from its results.
 */
class Compactor(private val llm: AgentLlmClient, val config: Config) {

    class Config(
        /** Tokens the model can see at once. */
        val contextWindow: Int,
        /** Room left for the answer and the results of the tool calls it may make. */
        val reserve: Int = defaultReserve(contextWindow),
        /** Tokens of the most recent conversation that stay as they are. */
        val keepRecent: Int = contextWindow / DEFAULT_KEEP_FRACTION,
        val estimateText: (String) -> Int = DocumentTextExtractor::estimateTokens,
    ) {
        companion object {
            const val MIN_RESERVE_TOKENS = 2048
            const val DEFAULT_KEEP_FRACTION = 4

            fun defaultReserve(contextWindow: Int): Int = maxOf(MIN_RESERVE_TOKENS, contextWindow / 8)
        }
    }

    /** What became of the conversation. [note] says so on screen. */
    class Result(val messages: List<AgentMessage>, /** Null when only tool results were cut back. */ val summary: String?) {
        val note: String get() = if (summary != null) SUMMARISED_NOTE else CUT_NOTE
    }

    /** Whether a request of [promptTokens] tokens leaves no room for an answer. */
    fun isNeeded(promptTokens: Int): Boolean = promptTokens + config.reserve > config.contextWindow

    fun estimateTokens(text: String): Int = config.estimateText(text)

    fun estimateTokens(messages: List<AgentMessage>): Int = messages.sumOf(::estimateTokens)

    fun estimateTokens(message: AgentMessage): Int = when (message) {
        is AgentMessage.User -> estimateTokens(message.text) + images(message.content)
        is AgentMessage.Assistant ->
            estimateTokens(message.text) + estimateTokens(message.thinking) + message.toolCalls.sumOf { estimateTokens(it.arguments) + MESSAGE_OVERHEAD }
        is AgentMessage.ToolResult -> estimateTokens(message.text) + MESSAGE_OVERHEAD + images(message.content)
    }

    /** A picture costs the model about as much as a page of text, whichever size it is shrunk to. */
    private fun images(content: List<ContentBlock>): Int = IMAGE_TOKENS * content.count { it is ContentBlock.Image }

    /**
     * Where the kept part of [messages] starts, or -1 when there is nothing
     * older worth cutting: a single turn, or one too recent to summarize.
     */
    fun cutPoint(messages: List<AgentMessage>): Int {
        // Walk back until the recent part is large enough.
        var budget = config.keepRecent
        var index = messages.size
        while (index > 0 && budget > 0) {
            index--
            budget -= estimateTokens(messages[index])
        }
        if (index <= 0) return -1
        // The cut is the start of a turn: the first user message from there on.
        val cut = (index until messages.size).firstOrNull { messages[it] is AgentMessage.User } ?: return -1
        return cut
    }

    /**
     * Shrinks [messages] for the model: a summary of the older turns in place
     * of them, or, when there is only one turn to shrink, its largest tool
     * results cut back. Null when nothing can be done, because the summary
     * failed or there is nothing large enough to cut.
     */
    suspend fun compact(messages: List<AgentMessage>): Result? {
        val cut = cutPoint(messages)
        if (cut <= 0) return shrinkToolResults(messages)
        val summary = summarize(messages.subList(0, cut)) ?: return null
        return Result(listOf(summaryMessage(summary)) + messages.drop(cut), summary)
    }

    private suspend fun summarize(old: List<AgentMessage>): String? {
        val request = AgentLlmRequest(SUMMARY_PROMPT, listOf(userMessage(render(old))), emptyList())
        val reply = try {
            llm.stream(request) { _, _ -> }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        val text = reply.text.trim()
        if (reply.stopReason == StopReason.ERROR || text.isEmpty()) return null
        return text.take(MAX_SUMMARY_CHARS)
    }

    /** The older turns as plain text for the model to summarize; long tool results keep their beginning. */
    fun render(messages: List<AgentMessage>): String = buildString {
        for (message in messages) {
            when (message) {
                is AgentMessage.User -> append("User: ").append(message.text).append('\n')
                is AgentMessage.Assistant -> {
                    if (message.text.isNotBlank()) append("Assistant: ").append(message.text).append('\n')
                    for (call in message.toolCalls) {
                        append("Assistant called ").append(call.name).append(" with ").append(call.arguments.take(ARGUMENT_CHARS)).append('\n')
                    }
                }
                is AgentMessage.ToolResult -> {
                    append(message.toolName).append(if (message.isError) " failed" else " returned")
                    append(": ").append(message.text.take(RESULT_CHARS)).append('\n')
                }
            }
        }
    }.trimEnd()

    /**
     * Turns too recent to summarize whose tool results do not fit: the largest
     * is cut back until they do. Null when they fit already, or when no result
     * is large enough to cut.
     */
    private fun shrinkToolResults(messages: List<AgentMessage>): Result? {
        if (!isNeeded(estimateTokens(messages))) return null
        var working = messages
        repeat(MAX_CUT_STEPS) {
            val index = working.indices
                .filter { working[it] is AgentMessage.ToolResult && (working[it] as AgentMessage.ToolResult).text.length >= MIN_CUT_CHARS }
                .maxByOrNull { (working[it] as AgentMessage.ToolResult).text.length }
                ?: return null
            val result = working[index] as AgentMessage.ToolResult
            working = working.toMutableList().also { it[index] = result.copy(content = toolResultText(halve(result.text))) }
            if (!isNeeded(estimateTokens(working))) return Result(working, null)
        }
        return null
    }

    private fun halve(text: String): String {
        val kept = text.length / 2
        return text.take(kept).trimEnd() + "\n\n[Cut from ${text.length} to $kept characters to fit the context.]"
    }

    companion object {
        const val SUMMARISED_NOTE = "The earlier conversation was summarised to fit the context."
        const val CUT_NOTE = "Old tool results were cut back to fit the context."
        const val NOTHING_NOTE = "There was nothing old enough to summarise yet."

        private const val MESSAGE_OVERHEAD = 16
        private const val IMAGE_TOKENS = 800
        private const val MAX_SUMMARY_CHARS = 4000
        private const val ARGUMENT_CHARS = 300
        private const val RESULT_CHARS = 500
        private const val MIN_CUT_CHARS = 400
        private const val MAX_CUT_STEPS = 12

        private val SUMMARY_PROMPT =
            "You summarise the older part of a conversation between a user and an AI assistant that can call tools. " +
                "The summary takes the place of that part, so the assistant can carry on with the user afterwards. " +
                "Keep every instruction, decision, fact, file name and number that later work depends on, and say which " +
                "requests are still open. Quote tool results only where their exact wording matters. " +
                "Write plain text with short headings, at most 600 words."

        private val SUMMARY_TAIL =
            "\n\n(An earlier part of this conversation was replaced by the summary above. Continue as if it had happened.)"

        private val OVERFLOW_PHRASES = listOf(
            "context size",
            "context length",
            "n_ctx",
            "exceed_context",
            "kv cache",
            "prompt is too long",
            "too many tokens",
        )

        /** The message the model sees in place of the summarized turns. */
        fun summaryMessage(summary: String): AgentMessage.User = userMessage("<summary>\n$summary\n</summary>$SUMMARY_TAIL")

        /** True when a model error says the request did not fit in the context. */
        fun looksLikeOverflow(errorMessage: String?): Boolean {
            val lower = errorMessage?.lowercase() ?: return false
            return OVERFLOW_PHRASES.any { it in lower }
        }
    }
}

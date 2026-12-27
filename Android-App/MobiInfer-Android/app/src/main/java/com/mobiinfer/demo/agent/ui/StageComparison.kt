package com.mobiinfer.demo.agent.ui

import com.mobiinfer.demo.LocalServerChatClient
import com.mobiinfer.demo.LocalServerChatClient.ChatMessage
import com.mobiinfer.demo.LocalServerChatClient.StreamEvent
import com.mobiinfer.demo.agent.ChatCompletionSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** A user-requested comparison of one visible answer. No tools or executable markup. */
internal class StageComparison(
    val enabled: (Action) -> Boolean,
    private val admitOnline: suspend () -> Boolean,
    private val online: suspend (String) -> String?,
    private val local: suspend (String) -> String?,
) {
    enum class Action(val key: String) {
        CREATE("stage_online_create"), UPDATE("stage_online_update")
    }

    data class Option(val title: String, val detail: String)
    enum class Route { LOCAL, ONLINE, LOCAL_FALLBACK }
    data class Result(val options: List<Option>, val route: Route)

    suspend fun generate(action: Action, answer: String): Result? {
        val text = excerpt(answer) ?: return null
        val requested = enabled(action)
        if (requested && admitOnline() && enabled(action)) {
            tryModel(online, text)?.let { return Result(it, Route.ONLINE) }
        }
        val rows = tryModel(local, text) ?: return null
        return Result(rows, if (requested) Route.LOCAL_FALLBACK else Route.LOCAL)
    }

    private suspend fun tryModel(call: suspend (String) -> String?, text: String): List<Option>? = try {
        withTimeoutOrNull(45_000L) { call(text)?.let { parse(it, text) } }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    companion object {
        const val TOKENS = 240
        // Small local models sometimes repeat example rows verbatim. Give only the format.
        const val SYSTEM = "Extract each option and its detail. Copy words from the user message exactly. " +
            "Output only lines in the format: name | detail. No header, no markdown."

        fun excerpt(answer: String): String? = answer.substringAfterLast("</think>").trim()
            .takeIf { it.isNotBlank() && "<think>" !in it }?.takeLast(2400)

        internal fun parse(output: String, answer: String): List<Option>? {
            val rows = output.trim().lines().filter(String::isNotBlank)
            if (rows.size !in 2..4) return null
            val options = rows.map { line ->
                val pair = line.split('|').map { it.trim().removeSurrounding("**").trim() }
                if (pair.size != 2) return null
                val (name, detail) = pair
                if (name.length !in 1..64 || detail.length !in 1..160 || name.startsWith('/') ||
                    pair.any { field -> field.none(Char::isLetterOrDigit) || !answer.contains(field, ignoreCase = true) ||
                        field.any { it.isISOControl() || it in "<>{}\u202a\u202b\u202c\u202d\u202e" } }
                ) return null
                Option(name, detail)
            }
            if (options.distinctBy { it.title.lowercase() }.size != options.size) return null
            // A reply can introduce all the names before describing them. Check
            // each mention up to the next alternative, including repeated names.
            for ((name, detail) in options) {
                if (detail.contains(name, ignoreCase = true)) continue
                var start = answer.indexOf(name, ignoreCase = true)
                while (start >= 0) {
                    val after = start + name.length
                    val pos = answer.indexOf(detail, after, ignoreCase = true)
                    if (pos < 0) return null
                    val crossed = options.any {
                        it.title != name && answer.indexOf(it.title, after, ignoreCase = true) in after until pos
                    }
                    if (!crossed) break
                    start = answer.indexOf(name, after, ignoreCase = true)
                }
                if (start < 0) return null
            }
            return options
        }

        suspend fun complete(source: ChatCompletionSource, text: String): String? {
            val request = LocalServerChatClient.ChatCompletionRequest(
                model = "",
                messages = listOf(ChatMessage.System(SYSTEM), ChatMessage.User(text)),
                maxTokens = TOKENS, enableThinking = false,
                sampling = LocalServerChatClient.SamplingOptions(temperature = 0f),
            )
            val output = StringBuilder()
            var complete = false
            source.stream(request).collect { event ->
                when (event) {
                    is StreamEvent.ContentDelta -> {
                        require(output.length + event.text.length <= 4096)
                        output.append(event.text)
                    }
                    is StreamEvent.Completed -> complete = event.finishReason == "stop" && event.toolCalls.isEmpty()
                    else -> Unit
                }
            }
            return output.toString().takeIf { complete }
        }
    }
}

package com.mobiinfer.demo.agent

/**
 * What a tool call looks like as text: on its card, and in a plain replay of
 * the conversation after an agent turn.
 */
internal object ToolCallText {

    private const val TRACE_ARGUMENT_CHARS = 60
    private const val TRACE_ERROR_CHARS = 160

    /** One argument a line as `query = …`; values that are not strings stay JSON. */
    fun arguments(json: String): String {
        val parsed = parse(json) ?: return json
        return parsed.entries.joinToString("\n") { (key, value) -> "$key = ${valueText(value)}" }
    }

    /**
     * One line for the chat history and the export: what was called, with
     * what, and how it went. The result itself is not repeated, only sized.
     */
    fun trace(name: String, arguments: String, result: String?, isError: Boolean): String {
        val args = parse(arguments) ?: emptyMap()
        val argText = args.entries.joinToString(", ") { (key, value) -> "$key: ${clip(valueText(value), TRACE_ARGUMENT_CHARS)}" }
        val outcome = when {
            result == null -> "no result"
            isError -> "failed: ${clip(oneLine(result), TRACE_ERROR_CHARS)}"
            else -> "${result.length} characters"
        }
        return "[$name($argText) -> $outcome]"
    }

    fun oneLine(text: String): String = text.trim().replace(WHITESPACE, " ")

    private val WHITESPACE = Regex("\\s+")

    private fun parse(json: String): Map<String, Any?>? = try {
        AgentJson.parseObject(json.ifBlank { "{}" })
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun valueText(value: Any?): String = when (value) {
        is String -> value
        null -> "null"
        is Double, is Long, is Boolean -> value.toString()
        else -> AgentJson.write(value)
    }

    private fun clip(text: String, max: Int): String =
        if (text.length <= max) text else text.take((max - 1).coerceAtLeast(1)) + "…"
}

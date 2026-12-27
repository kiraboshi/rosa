package com.mobiinfer.demo.agent

/** Measured at the harness boundary. Counts only, never retain a request or its content. */
internal object RequestFootprint {
    fun measure(request: AgentLlmRequest, window: Int?): Map<String, Any?> {
        var images = 0
        var arguments = 0
        var reasoning = 0
        val text = mutableMapOf<String, Int>()
        for (message in request.messages) {
            val blocks = when (message) {
                is AgentMessage.User -> message.content
                is AgentMessage.Assistant -> message.content
                is AgentMessage.ToolResult -> message.content
            }
            for (block in blocks) when (block) {
                is ContentBlock.Image -> images++
                is ContentBlock.ToolCall -> arguments += block.arguments.length
                is ContentBlock.Thinking -> reasoning += block.thinking.length
                is ContentBlock.Text -> text[message.role] = (text[message.role] ?: 0) + block.text.length
            }
        }
        val groups = request.tools.groupBy { ToolGroups.groupOf(it.name)?.key ?: "core" }
        val sizes = groups.mapValues { JsonSchema.toolDefinitionsJson(it.value).length }
        val total = if (sizes.isEmpty()) 0 else sizes.values.sum() - sizes.size + 1
        // Removing an optional group would also remove the adjacent JSON comma.
        val savings = sizes.mapValues { if (sizes.size > 1) it.value - 1 else total }
        return mapOf("configuredWindowTokens" to window, "systemChars" to request.systemPrompt.length,
            "messages" to request.messages.groupingBy { it.role }.eachCount(), "textChars" to text,
            "argumentChars" to arguments, "reasoningChars" to reasoning, "images" to images,
            "toolCount" to request.tools.size, "toolJsonChars" to total,
            "toolJsonCharsSavedIfOmitted" to savings.filterKeys { it != "core" },
            "groupSizes" to groups.mapValues { it.value.size },
            "offered" to request.tools.take(96).map { it.name })
    }
}

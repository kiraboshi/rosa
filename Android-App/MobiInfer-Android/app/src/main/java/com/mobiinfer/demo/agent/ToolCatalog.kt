package com.mobiinfer.demo.agent

/**
 * What the model is offered: every tool there is, less the ones the phone
 * cannot run just now and the groups not loaded for this conversation.
 *
 * Asked afresh for each request, so a group loaded during a run, or a
 * capability switched on meanwhile, is in the next one.
 */
class ToolCatalog(
    private val all: () -> List<AgentTool>,
    private val canRun: (String) -> Boolean,
    val loaded: LoadedTools = LoadedTools(),
) {
    /** The conversation whose groups count: the run in progress, or the last one. */
    var sessionId: () -> String? = { null }

    /** The tools the model sees in a request right now. */
    fun current(): List<AgentTool> {
        val session = sessionId()
        return all().filter { canRun(it.name) && loaded.offers(session, it.name) }
    }

    /** The groups not on offer in this conversation just now; all of them before any conversation. */
    fun unloaded(): List<ToolGroups.Group> = loaded.unloaded(sessionId())

    /** True when [key] is on offer in this conversation. */
    fun isLoaded(key: String): Boolean = loaded.isLoaded(sessionId(), key)

    /** What loading [group] would bring, each with the first sentence of what it is for. */
    fun describe(group: ToolGroups.Group): List<Pair<String, String>> =
        all().filter { it.name in group.tools && canRun(it.name) }.map { tool -> tool.name to summary(tool) }

    fun explain(name: String): Map<String, Any?> {
        val group = ToolGroups.groupOf(name)
        val tool = all().find { it.name == name }
        val status = when {
            tool == null -> "UNKNOWN"
            !canRun(name) -> "ACCESS_UNAVAILABLE"
            !loaded.offers(sessionId(), name) -> "GROUP_NOT_LOADED"
            else -> "OFFERED"
        }
        return mapOf("status" to status, "group" to group?.key,
            "next" to when (status) {
                "GROUP_NOT_LOADED" -> "load_tools group=${group?.key}"
                "ACCESS_UNAVAILABLE" -> "Review Permissions & access"
                "OFFERED" -> "Check schema and runtime prerequisites. Consent is still enforced at execution."
                else -> "Check tool name"
            }, "schema" to tool?.schema)
    }

    private fun summary(tool: AgentTool): String = tool.description.substringBefore(". ").trimEnd('.')
}

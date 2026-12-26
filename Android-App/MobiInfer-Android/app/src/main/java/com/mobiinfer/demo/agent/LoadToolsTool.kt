package com.mobiinfer.demo.agent

/**
 * `load_tools`: brings a group of tools into this conversation. The request
 * of the next step carries them, the way it does after a plugin is installed.
 *
 * Made afresh whenever the tools are asked for, so that what it says about
 * the groups is true at that moment: once they are all on offer it says so.
 */
class LoadToolsTool(private val catalog: () -> ToolCatalog, private val loaded: LoadedTools) {

    /** The tool as it stands just now: what it says about the groups is read from the catalog at this call. */
    fun create(): AgentTool {
        val waiting = catalog().unloaded()
        val description = if (waiting.isEmpty()) {
            "Brings in a group of tools that is not offered yet; every group is on offer in this conversation already."
        } else {
            "Brings in a group of tools that is not offered yet, for the rest of this conversation: they are there " +
                "from your next step. Groups: " + ToolGroups.describe(waiting)
        }
        return AgentTool(
            name = NAME,
            label = "Load tools",
            description = description,
            parameters = AgentJson.write(
                mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "group" to mapOf("type" to "string", "enum" to ToolGroups.ALL.map { it.key }, "description" to "Which group."),
                    ),
                    "required" to listOf("group"),
                    "additionalProperties" to false,
                ),
            ),
            executionMode = ToolExecutionMode.SEQUENTIAL,
        ) {
            val key = args.string("group").trim()
            val group = ToolGroups.byKey(key)
                ?: throw AgentArgError("There is no group of tools named \"$key\". There are: ${ToolGroups.ALL.map { it.key }}")
            val session = catalog().sessionId()
                ?: throw IllegalStateException("This conversation has no name yet, so there is nowhere to load the group into")
            val already = loaded.isLoaded(session, key)
            loaded.load(session, key)
            val brought = catalog().describe(group)
            AgentToolResult.text(
                (if (already) "The $key tools were on offer already: " else "Loaded $key. From your next step you have: ") +
                    brought.joinToString("; ") { (name, what) -> "$name ($what)" },
            )
        }
    }

    companion object {
        const val NAME = "load_tools"
    }
}

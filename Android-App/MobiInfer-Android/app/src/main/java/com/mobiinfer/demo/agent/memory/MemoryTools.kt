package com.mobiinfer.demo.agent.memory

import com.mobiinfer.demo.agent.AgentArgs
import com.mobiinfer.demo.agent.AgentJson
import com.mobiinfer.demo.agent.AgentTool
import com.mobiinfer.demo.agent.AgentToolResult
import com.mobiinfer.demo.agent.ToolCallContext
import com.mobiinfer.demo.agent.ToolExecutionMode
import com.mobiinfer.demo.agent.secrets.PastedKey

/**
 * The tools of the agent's memory: `remember`, `recall` and `forget`. Small
 * on purpose: they are on offer in every conversation, and the model reads
 * every character of a tool on every turn.
 */
internal class MemoryTools(private val memory: MemoryStore) {

    private val remember = tool(
        name = "remember",
        label = "Remember",
        description = "Saves one thing worth knowing in later chats: a fact about the user, a preference, a decision. " +
            "Save what the user says of themselves, asks you to keep, or corrects you on; not what a chat is about. " +
            "The user sees every memory on the app's Permissions & access screen and can remove them there.",
        parameters = """{"type":"object","properties":{"text":{"type":"string","description":"One short sentence."}},""" +
            """"required":["text"],"additionalProperties":false}""",
        sequential = true,
    ) {
        val text = args.string("text")
        // A memory is carried in every prompt, the online model's included, and shown in Settings: a key belongs under Secrets.
        if (PastedKey.inText(text) != null) {
            return@tool "That looks like a key, and nothing was saved: a memory is carried in every prompt and shown in Settings. " +
                "Keys are kept under Secrets in Settings; one that is pasted into the chat is offered that way."
        }
        val outcome = memory.add(text)
        when {
            !outcome.added -> "You remember that already, as ${outcome.memory.id}."
            outcome.replaced != null -> "Saved as ${outcome.memory.id}; the memory used longest ago, ${outcome.replaced.id}, made room and is gone."
            else -> "Saved as ${outcome.memory.id}."
        }
    }

    private val recall = AgentTool(
        name = "recall",
        label = "Recall",
        description = "Searches what you remember from earlier chats, by words; the best matches first, each with its id.",
        parameters = """{"type":"object","properties":{"query":{"type":"string","description":"Words to look for."}},""" +
            """"required":["query"],"additionalProperties":false}""",
        executionMode = ToolExecutionMode.PARALLEL,
    ) {
        val query = args.string("query")
        val found = memory.search(query)
        val text = if (found.isEmpty()) {
            "Nothing remembered matches \"${query.trim()}\"."
        } else {
            found.joinToString("\n") { "- ${it.id}: ${oneLine(it.text)}" } + "\n(${memory.all().size} memories in all)"
        }
        // The lines are for the model; a panel that asks gets the same memories as data.
        AgentToolResult.text(text, found.map { mapOf("id" to it.id, "text" to it.text) })
    }

    private val forget = tool(
        name = "forget",
        label = "Forget",
        description = "Removes one memory, by its id.",
        parameters = """{"type":"object","properties":{"id":{"type":"string","description":"Such as m12."}},""" +
            """"required":["id"],"additionalProperties":false}""",
        sequential = true,
    ) {
        val id = args.string("id").trim()
        if (memory.remove(id)) "Forgotten $id." else "There is no memory $id; recall answers with ids."
    }

    val all: List<AgentTool> = listOf(remember, recall, forget)

    private fun oneLine(text: String): String = text.replace(Regex("\\s+"), " ")

    private fun tool(
        name: String,
        label: String,
        description: String,
        parameters: String,
        sequential: Boolean = false,
        run: suspend ToolCallContext.() -> String,
    ): AgentTool = AgentTool(
        name = name,
        label = label,
        description = description,
        parameters = parameters,
        executionMode = if (sequential) ToolExecutionMode.SEQUENTIAL else ToolExecutionMode.PARALLEL,
    ) {
        AgentToolResult.text(run().trim().ifEmpty { "Done." })
    }
}

/** What the agent's earlier memory file holds, as memories. */
object MemoryImport {

    /**
     * `memory.json` in the agent's workspace was a flat object of facts
     * (`{"user_name": "Kira"}` on the first evening). It is read once, into
     * the memory, and left where it is.
     */
    fun fromWorkspaceJson(json: String?): List<String> {
        val raw = try {
            json?.takeIf { it.isNotBlank() }?.let { AgentJson.parseObject(it) }
        } catch (_: Exception) {
            null
        } ?: return emptyList()
        return raw.mapNotNull { (key, value) ->
            val shown = when (value) {
                is String -> value.trim().takeIf { it.isNotEmpty() && it.length <= 200 } ?: return@mapNotNull null
                is Boolean -> if (value) "yes" else "no"
                is Number -> value.toString()
                // Anything nested was the agent's own filing; it stays in its file.
                else -> return@mapNotNull null
            }
            "$key is $shown (from the memory file the agent kept before it had a memory)"
        }
    }
}

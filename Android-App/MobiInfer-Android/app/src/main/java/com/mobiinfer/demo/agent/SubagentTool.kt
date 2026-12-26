package com.mobiinfer.demo.agent

import java.util.TimeZone

/**
 * Hands a self-contained task to a subagent: its own loop and context, and a
 * narrower set of tools. The parent gets only the final answer, so a long
 * search costs the parent's small context one tool result instead of the
 * whole trail.
 *
 * Depth is one: a subagent never gets this tool, whatever a role asks for.
 * Its turns are capped well below the parent's. It is the same agent in a
 * role: it starts from the agent's own prompt, written or built-in.
 */
class SubagentTool(
    private val llm: AgentLlmClient,
    /** What the parent agent has; the subagent gets a subset of it. */
    parentTools: Collection<AgentTool>,
    roles: Collection<AgentRole>,
    private val now: () -> Long = System::currentTimeMillis,
    private val timeZone: () -> TimeZone = TimeZone::getDefault,
    /** The agent's own prompt as it stands, read whenever a task is handed over; null for the built-in one. */
    private val prompt: () -> String? = { null },
) {
    /** The general-purpose role first, and only once. */
    private val roles = listOf(AgentRoles.GENERAL) + roles.filter { it.name != AgentRoles.GENERAL.name }

    private val parentTools = parentTools.filterNot { it.name == NAME }

    val tool = AgentTool(
        name = NAME,
        label = "Hand a task to a subagent",
        description = DESCRIPTION + this.roles.joinToString("") { "\n- ${it.name}: ${it.description}" },
        parameters = AgentJson.write(
            mapOf(
                "type" to "object",
                "required" to listOf("role", "task"),
                "properties" to mapOf(
                    "role" to mapOf(
                        "type" to "string",
                        "enum" to this.roles.map { it.name },
                        "description" to "The subagent to hand the task to.",
                    ),
                    "task" to mapOf(
                        "type" to "string",
                        "description" to "The goal, what is known already, and what to report back.",
                    ),
                ),
                "additionalProperties" to false,
            )
        ),
        // One model serves both, so two subagents cannot work at the same time.
        executionMode = ToolExecutionMode.SEQUENTIAL,
    ) { dispatch(args, onUpdate) }

    private suspend fun dispatch(args: AgentArgs, onUpdate: suspend (AgentToolResult) -> Unit): AgentToolResult {
        val wanted = args.string("role")
        val role = roles.firstOrNull { it.name == wanted }
            ?: throw IllegalArgumentException("There is no subagent named \"$wanted\". Available: ${roles.joinToString { it.name }}")
        val task = args.string("task").trim()
        if (task.isEmpty()) throw IllegalArgumentException("Argument \"task\" must say what the subagent is to do")

        val tools = parentTools.filter { role.tools == null || it.name in role.tools }
        val brief = role.instructions.trim()
        val systemPrompt = SystemPromptBuilder.build(
            SystemPromptBuilder.Options(
                tools = tools,
                now = now(),
                timeZone = timeZone(),
                prompt = prompt(),
                appendSystemPrompt = if (brief.isEmpty()) null else "Your role: ${role.name}. $brief",
            )
        )
        val loop = AgentLoop(llm, AgentLoopConfig(maxTurns = MAX_TURNS))
        val progress = Progress()
        val produced = loop.run(listOf(userMessage(task)), AgentContext(systemPrompt, ArrayList(), tools)) { event ->
            progress.on(event)?.let { onUpdate(AgentToolResult.text(it)) }
        }
        val final = produced.lastOrNull { it is AgentMessage.Assistant } as AgentMessage.Assistant
        if (final.stopReason == StopReason.ERROR) {
            throw IllegalStateException("The subagent failed: ${final.errorMessage}")
        }
        return AgentToolResult.text(final.text.trim().ifEmpty { NO_ANSWER }.take(MAX_RESULT_CHARS))
    }

    /** What the parent's card shows while the subagent works: its steps, and its latest words. */
    private class Progress {
        private val steps = ArrayList<String>()
        private var words = ""
        private var shownAt = 0

        fun on(event: AgentEvent): String? {
            var step = false
            when (event) {
                is AgentEvent.ToolExecutionStart -> {
                    steps += "${event.toolName}..."
                    step = true
                }
                is AgentEvent.ToolExecutionEnd -> {
                    // The step's start line gives way to how it went.
                    if (steps.isNotEmpty()) steps.removeAt(steps.size - 1)
                    steps += "${event.toolName}: " + (if (event.isError) "failed" else "${event.result.text.length} characters")
                    step = true
                }
                is AgentEvent.MessageUpdate -> words = event.message.text
                else -> return null
            }
            val text = (steps + listOf(words.take(WORDS_CHARS)).filter { it.isNotBlank() }).joinToString("\n")
            // Every step is shown at once; the words it writes only now and then.
            if (!step && text.length - shownAt < SHOW_EVERY_CHARS) return null
            shownAt = text.length
            return text
        }
    }

    companion object {
        const val NAME = "subagent"
        const val MAX_TURNS = 6
        const val MAX_RESULT_CHARS = 6000

        private const val WORDS_CHARS = 300
        private const val SHOW_EVERY_CHARS = 80
        private const val NO_ANSWER = "(The subagent stopped without giving an answer.)"

        private const val DESCRIPTION =
            "Hands a task to a subagent that works on it with its own context and reports back only the final answer. " +
                "Use it for lookups that take many steps. " +
                "The task must stand on its own: the subagent sees nothing of this conversation. Roles:"
    }
}

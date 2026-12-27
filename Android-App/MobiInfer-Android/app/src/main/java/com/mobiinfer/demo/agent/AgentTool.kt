package com.mobiinfer.demo.agent

/**
 * Final or partial result of a tool, as in pi-agent-core. Tools report failure
 * by throwing; the loop turns that into a tool result with `isError = true`.
 */
class AgentToolResult(
    val content: List<ContentBlock>,
    /** Free-form data for logs or UI rendering; never sent to the model. */
    val details: Any? = null,
    /**
     * Hint that the agent should stop after the current tool batch. It only
     * takes effect when every result in the batch sets it.
     */
    val terminate: Boolean? = null,
    /** Structured cause for runtime events. Never included in tool content. */
    val failure: AppEvent.Failure? = null,
) {
    /** The text blocks joined with a newline; images are left out. */
    val text: String get() = content.filterIsInstance<ContentBlock.Text>().joinToString("\n") { it.text }

    companion object {
        fun text(text: String, details: Any? = null, terminate: Boolean? = null): AgentToolResult =
            AgentToolResult(listOf(ContentBlock.Text(text)), details, terminate)

        fun error(message: String, failure: AppEvent.Failure = AppEvent.Failure.OTHER, details: Any? = null): AgentToolResult =
            AgentToolResult(listOf(ContentBlock.Text(message)), details = details, failure = failure)
    }
}

/** How calls from a single assistant message run relative to each other. */
enum class ToolExecutionMode {
    SEQUENTIAL,
    PARALLEL,
}

/**
 * Arguments handed to a tool after they were validated against the tool's
 * schema. Numbers arrive as [Long] or [Double]; the accessors convert and
 * throw [AgentArgError] with a message the model can act on.
 */
class AgentArgs(val raw: Map<String, Any?>) {
    operator fun get(key: String): Any? = raw[key]

    fun contains(key: String): Boolean = raw.containsKey(key)

    fun string(key: String): String = when (val value = raw[key]) {
        is String -> value
        is Number, is Boolean -> value.toString()
        else -> throw AgentArgError("Argument \"$key\" must be a string")
    }

    fun optionalString(key: String): String? = if (raw[key] == null) null else string(key)

    fun int(key: String): Int {
        val value = raw[key]
        return when (value) {
            is Int -> value
            is Long -> if (value in Int.MIN_VALUE..Int.MAX_VALUE) value.toInt() else throw AgentArgError("Argument \"$key\" is out of integer range")
            is Double -> if (value.isFinite() && value == Math.rint(value)) value.toInt() else throw AgentArgError("Argument \"$key\" must be an integer")
            else -> throw AgentArgError("Argument \"$key\" must be an integer")
        }
    }

    fun optionalInt(key: String): Int? = if (raw[key] == null) null else int(key)

    fun long(key: String): Long {
        val value = raw[key]
        return when (value) {
            is Int -> value.toLong()
            is Long -> value
            is Double -> if (value.isFinite() && value == Math.rint(value)) value.toLong() else throw AgentArgError("Argument \"$key\" must be an integer")
            else -> throw AgentArgError("Argument \"$key\" must be an integer")
        }
    }

    fun double(key: String): Double {
        val value = raw[key]
        return when (value) {
            is Number -> value.toDouble().takeIf { it.isFinite() } ?: throw AgentArgError("Argument \"$key\" must be a finite number")
            else -> throw AgentArgError("Argument \"$key\" must be a number")
        }
    }

    fun optionalDouble(key: String): Double? = if (raw[key] == null) null else double(key)

    fun boolean(key: String): Boolean {
        val value = raw[key]
        return value as? Boolean ?: throw AgentArgError("Argument \"$key\" must be true or false")
    }

    fun optionalBoolean(key: String): Boolean? = if (raw[key] == null) null else boolean(key)

    fun stringList(key: String): List<String> {
        val value = raw[key]
        if (value is List<*> && value.all { it is String }) return value.map { it as String }
        throw AgentArgError("Argument \"$key\" must be a list of strings")
    }
}

/** Thrown by [AgentArgs] accessors; the message is returned to the model as a tool error. */
class AgentArgError(message: String) : IllegalArgumentException(message)

/** What a tool gets: its call id, validated arguments and a channel for partial results. */
class ToolCallContext(
    val toolCallId: String,
    val args: AgentArgs,
    val onUpdate: suspend (AgentToolResult) -> Unit,
)

/**
 * Tool definition used by the agent runtime (pi-agent-core's `AgentTool`).
 *
 * [parameters] is a JSON Schema describing one object: the tool arguments.
 * [execute] must throw on failure rather than encode errors in its content.
 */
class AgentTool(
    val name: String,
    val label: String,
    val description: String,
    val parameters: String,
    val executionMode: ToolExecutionMode = ToolExecutionMode.PARALLEL,
    /** Compatibility shim for raw arguments before schema validation. */
    val prepareArguments: ((String) -> String)? = null,
    val execute: suspend ToolCallContext.() -> AgentToolResult,
) {
    /** [parameters] parsed once, so a malformed schema fails at registration, not mid-run. */
    internal val schema: Map<String, Any?> = AgentJson.parseObject(parameters)

    init {
        require(TOOL_NAME.matches(name)) {
            "Tool name '$name' must be 1-64 characters: letters, digits, '_' or '-'"
        }
        require(schema["type"] == "object") {
            "Tool '$name': parameters schema must describe an object (\"type\": \"object\")"
        }
    }

    companion object {
        private val TOOL_NAME = Regex("^[A-Za-z0-9_-]{1,64}$")
    }
}

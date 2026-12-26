package com.mobiinfer.demo.agent

import com.mobiinfer.demo.LocalServerChatClient
import com.mobiinfer.demo.MoeProfile

/**
 * JSON reading and writing for the harness. Reading goes through the app's
 * existing [LocalServerChatClient.MinimalJson] (pure Kotlin, so it works in
 * JVM unit tests, unlike `org.json`); writing is a small deterministic
 * serializer for the maps and lists the harness produces.
 *
 * Numbers read back as [Long] (integers) or [Double] (anything with a
 * fraction or exponent).
 */
internal object AgentJson {

    fun parseObject(json: String): Map<String, Any?> {
        val parsed = try {
            LocalServerChatClient.MinimalJson.parse(json)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid JSON: ${e.message}", e)
        }
        if (parsed !is Map<*, *>) throw IllegalArgumentException("Expected a JSON object")
        return parsed.entries.associate { (key, value) -> key.toString() to value }
    }

    /**
     * Parses a tool-call `arguments` string. Models emit an empty string for a
     * no-argument call, which means the empty object.
     */
    fun parseArguments(arguments: String): Map<String, Any?> =
        if (arguments.isBlank()) emptyMap() else parseObject(arguments)

    fun write(value: Any?): String {
        val sb = StringBuilder(256)
        writeValue(sb, value)
        return sb.toString()
    }

    fun quote(text: String): String = MoeProfile.escapeJsonString(text)

    private fun writeValue(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is String -> sb.append(MoeProfile.escapeJsonString(value))
            is Boolean -> sb.append(value)
            is Double -> {
                require(value.isFinite()) { "Cannot write non-finite number $value" }
                sb.append(value)
            }
            is Float -> {
                require(value.isFinite()) { "Cannot write non-finite number $value" }
                sb.append(value)
            }
            is Number -> sb.append(value)
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((key, entry) in value) {
                    if (!first) sb.append(',')
                    first = false
                    sb.append(MoeProfile.escapeJsonString(key.toString())).append(':')
                    writeValue(sb, entry)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (entry in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeValue(sb, entry)
                }
                sb.append(']')
            }
            else -> throw IllegalArgumentException("Cannot write ${value.javaClass.simpleName} as JSON")
        }
    }
}

package com.mobiinfer.demo.agent

/**
 * Validation of tool arguments against the part of JSON Schema the harness
 * tools use (pi-agent-core validates with a full TypeBox/AJV setup; a small
 * on-device subset keeps the APK lean).
 *
 * Supported keywords: `type`, `enum`, `const`, `required`, `properties`,
 * `additionalProperties`, `items`, `minItems`, `maxItems`, `minimum`,
 * `maximum`, `exclusiveMinimum`, `exclusiveMaximum`, `minLength`, `maxLength`,
 * `anyOf`, `oneOf`, `allOf`. Anything else is ignored.
 */
object JsonSchema {

    /** Returns the first violation, or null when [value] satisfies [schema]. */
    fun validate(schema: Map<String, Any?>, value: Any?, path: String = "arguments"): String? {
        val violations = ArrayList<String>(1)
        check(schema, value, path, violations)
        return violations.firstOrNull()
    }

    /** The OpenAI `tools` array for a tool set. */
    fun toolDefinitionsJson(tools: List<AgentTool>): String {
        val sb = StringBuilder(256)
        sb.append('[')
        tools.forEachIndexed { index, tool ->
            if (index > 0) sb.append(',')
            sb.append("{\"type\":\"function\",\"function\":")
            AgentJson.write(
                linkedMapOf(
                    "name" to tool.name,
                    "description" to tool.description,
                    "parameters" to tool.schema,
                ),
            ).let { sb.append(it) }
            sb.append('}')
        }
        sb.append(']')
        return sb.toString()
    }

    private fun check(schema: Map<String, Any?>, value: Any?, path: String, violations: MutableList<String>) {
        fun fail(message: String) {
            if (violations.isEmpty()) violations += "$path: $message"
        }

        schema["type"]?.let { type ->
            val expected = when (type) {
                is List<*> -> type.map { it.toString() }
                else -> listOf(type.toString())
            }
            if (expected.none { matchesType(it, value) }) {
                fail("expected ${expected.joinToString(" or ")}, got ${describe(value)}")
                return
            }
        }

        schema["enum"]?.let { allowed ->
            if (allowed is List<*> && allowed.none { jsonEquals(it, value) }) {
                fail("must be one of ${AgentJson.write(allowed)}")
            }
        }
        schema["const"]?.let { constant ->
            if (!jsonEquals(constant, value)) fail("must be ${AgentJson.write(constant)}")
        }

        schema["anyOf"]?.let { options ->
            if (options is List<*>) {
                val ok = options.any { option ->
                    option is Map<*, *> && JsonSchema.validate(option.toStringKeys(), value, path) == null
                }
                if (!ok) fail("does not match any allowed shape")
            }
        }
        schema["oneOf"]?.let { options ->
            if (options is List<*>) {
                val matches = options.count { option ->
                    option is Map<*, *> && JsonSchema.validate(option.toStringKeys(), value, path) == null
                }
                if (matches != 1) fail("must match exactly one allowed shape (matched $matches)")
            }
        }
        schema["allOf"]?.let { options ->
            if (options is List<*>) {
                options.forEach { option ->
                    if (option is Map<*, *>) check(option.toStringKeys(), value, path, violations)
                }
            }
        }
        if (violations.isNotEmpty()) return

        if (value is Number) {
            val number = value.toDouble()
            if (!number.isFinite()) {
                fail("must be a finite number")
                return
            }
            schema["minimum"]?.asDoubleOrNull()?.let { if (number < it) fail("must be >= ${it.plain()}") }
            schema["maximum"]?.asDoubleOrNull()?.let { if (number > it) fail("must be <= ${it.plain()}") }
            schema["exclusiveMinimum"]?.asDoubleOrNull()?.let { if (number <= it) fail("must be > ${it.plain()}") }
            schema["exclusiveMaximum"]?.asDoubleOrNull()?.let { if (number >= it) fail("must be < ${it.plain()}") }
        }

        if (value is String) {
            val length = value.codePointCount(0, value.length)
            schema["minLength"]?.asDoubleOrNull()?.let { if (length < it) fail("must be at least ${it.plain()} characters") }
            schema["maxLength"]?.asDoubleOrNull()?.let { if (length > it) fail("must be at most ${it.plain()} characters") }
        }

        if (value is Map<*, *>) {
            val objectValue = value.toStringKeys()
            schema["required"]?.let { required ->
                if (required is List<*>) {
                    required.forEach { key ->
                        val name = key.toString()
                        if (!objectValue.containsKey(name)) fail("missing required property \"$name\"")
                    }
                }
            }
            schema["properties"]?.let { properties ->
                if (properties is Map<*, *>) {
                    properties.toStringKeys().forEach { (name, propertySchema) ->
                        if (objectValue.containsKey(name) && propertySchema is Map<*, *>) {
                            check(propertySchema.toStringKeys(), objectValue[name], "$path.$name", violations)
                        }
                    }
                }
            }
            if (schema["additionalProperties"] == false) {
                val declared = (schema["properties"] as? Map<*, *>)?.keys?.map { it.toString() }?.toSet().orEmpty()
                objectValue.keys.firstOrNull { it !in declared }?.let { unknown ->
                    fail("unexpected property \"$unknown\"")
                }
            }
        }

        if (value is List<*>) {
            schema["minItems"]?.asDoubleOrNull()?.let { if (value.size < it) fail("must have at least ${it.plain()} items") }
            schema["maxItems"]?.asDoubleOrNull()?.let { if (value.size > it) fail("must have at most ${it.plain()} items") }
            schema["items"]?.let { items ->
                if (items is Map<*, *>) {
                    value.forEachIndexed { index, item ->
                        check(items.toStringKeys(), item, "$path[$index]", violations)
                    }
                }
            }
        }
    }

    private fun matchesType(expected: String, value: Any?): Boolean = when (expected) {
        "string" -> value is String
        "number" -> value is Number
        // JSON Schema counts 1.0 as an integer.
        "integer" -> value is Long || value is Int ||
            (value is Double && value.isFinite() && value == Math.rint(value))
        "boolean" -> value is Boolean
        "object" -> value is Map<*, *>
        "array" -> value is List<*>
        "null" -> value == null
        else -> true
    }

    private fun describe(value: Any?): String = when (value) {
        null -> "null"
        is String -> "a string"
        is Long, is Int -> "an integer"
        is Double -> "a number"
        is Boolean -> "a boolean"
        is Map<*, *> -> "an object"
        is List<*> -> "an array"
        else -> value.javaClass.simpleName
    }

    /** JSON equality: 1 and 1.0 are the same value. */
    private fun jsonEquals(a: Any?, b: Any?): Boolean {
        if (a is Number && b is Number) return a.toDouble() == b.toDouble()
        return a == b
    }

    private fun Map<*, *>.toStringKeys(): Map<String, Any?> =
        entries.associate { (key, value) -> key.toString() to value }

    private fun Any?.asDoubleOrNull(): Double? = (this as? Number)?.toDouble()?.takeIf { it.isFinite() }

    /** Schema limits are parsed as 1.0; a model reads "1" better than "1.0". */
    private fun Double.plain(): String =
        if (isFinite() && this == Math.rint(this)) toLong().toString() else toString()
}

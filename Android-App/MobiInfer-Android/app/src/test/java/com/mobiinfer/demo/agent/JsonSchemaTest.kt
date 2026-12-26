package com.mobiinfer.demo.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class JsonSchemaTest {

    private val schema = AgentJson.parseObject(
        """
        {
          "type": "object",
          "required": ["query", "count"],
          "additionalProperties": false,
          "properties": {
            "query": {"type": "string", "minLength": 1, "maxLength": 8},
            "count": {"type": "integer", "minimum": 1, "maximum": 10},
            "ratio": {"type": "number"},
            "verbose": {"type": "boolean"},
            "tags": {"type": "array", "items": {"type": "string"}, "maxItems": 2},
            "mode": {"enum": ["fast", "slow"]},
            "filter": {
              "type": "object",
              "properties": {"field": {"type": "string"}, "limit": {"type": ["integer", "null"]}}
            },
            "page": {"anyOf": [{"type": "integer"}, {"type": "string"}]}
          }
        }
        """.trimIndent()
    )

    @Test
    fun acceptsAWellFormedObjectIncludingIntegralDoublesAndNullVariants() {
        assertNull(
            validate(
                """{"query":"kira","count":3,"ratio":0.5,"verbose":true,"tags":["a"],
                    "mode":"fast","filter":{"field":"name","limit":null},"page":"two"}""",
            ),
        )
        // JSON Schema counts 1.0 as an integer.
        assertNull(validate("""{"query":"kira","count":3.0,"page":1}"""))
    }

    @Test
    fun reportsMissingWrongTypedAndUnexpectedPropertiesWithAPointer() {
        assertEquals("""arguments: missing required property "count"""", validate("""{"query":"kira"}"""))
        assertEquals("arguments.count: expected integer, got a string", validate("""{"query":"kira","count":"3"}"""))
        assertEquals("arguments.query: must be at least 1 characters", validate("""{"query":"","count":1}"""))
        assertEquals("arguments.query: must be at most 8 characters", validate("""{"query":"123456789","count":1}"""))
        assertEquals("arguments.count: must be >= 1", validate("""{"query":"kira","count":0}"""))
        assertEquals("arguments.count: must be <= 10", validate("""{"query":"kira","count":11}"""))
        assertEquals("arguments: unexpected property \"extra\"", validate("""{"query":"kira","count":1,"extra":1}"""))
        assertEquals("arguments.tags[1]: expected string, got an integer", validate("""{"query":"kira","count":1,"tags":["a",2]}"""))
        assertEquals("arguments.tags: must have at most 2 items", validate("""{"query":"kira","count":1,"tags":["a","b","c"]}"""))
        assertEquals("""arguments.mode: must be one of ["fast","slow"]""", validate("""{"query":"kira","count":1,"mode":"turbo"}"""))
        assertEquals("arguments.page: does not match any allowed shape", validate("""{"query":"kira","count":1,"page":true}"""))
        assertEquals(
            "arguments.filter.limit: expected integer or null, got a string",
            validate("""{"query":"kira","count":1,"filter":{"limit":"5"}}"""),
        )
    }

    @Test
    fun rejectsArgumentsThatAreNotAnObject() {
        val array = com.mobiinfer.demo.LocalServerChatClient.MinimalJson.parse("[1,2]")
        assertEquals("arguments: expected object, got an array", JsonSchema.validate(schema, array))
        assertThrows(IllegalArgumentException::class.java) { AgentJson.parseArguments("[1,2]") }
        assertThrows(IllegalArgumentException::class.java) { AgentJson.parseArguments("{not json") }
        // Models emit an empty string for a call without arguments.
        assertEquals(emptyMap<String, Any?>(), AgentJson.parseArguments(""))
    }

    @Test
    fun toolDefinitionsAreTheOpenAiArrayOfFunctions() {
        val tool = AgentTool("get_time", "Current time", "Returns the time", """{"type":"object","properties":{}}""") {
            AgentToolResult.text("x")
        }
        assertEquals(
            """[{"type":"function","function":{"name":"get_time","description":"Returns the time",""" +
                """"parameters":{"type":"object","properties":{}}}}]""",
            JsonSchema.toolDefinitionsJson(listOf(tool)),
        )
        assertEquals("[]", JsonSchema.toolDefinitionsJson(emptyList()))
    }

    @Test
    fun aToolMustHaveAValidNameAndAnObjectSchema() {
        assertThrows(IllegalArgumentException::class.java) {
            AgentTool("bad", "Bad", "Not an object", """["a"]""") { AgentToolResult.text("x") }
        }
        assertThrows(IllegalArgumentException::class.java) {
            AgentTool("bad", "Bad", "A string", """"text"""") { AgentToolResult.text("x") }
        }
        assertThrows(IllegalArgumentException::class.java) {
            AgentTool("bad", "Bad", "No type", """{"properties":{}}""") { AgentToolResult.text("x") }
        }
        assertThrows(IllegalArgumentException::class.java) {
            AgentTool("not valid!", "Bad", "Bad name", """{"type":"object"}""") { AgentToolResult.text("x") }
        }
    }

    private fun validate(args: String): String? = JsonSchema.validate(schema, AgentJson.parseArguments(args))
}

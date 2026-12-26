package com.mobiinfer.demo.agent

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

class DefaultToolsTest {

    /** Calls a tool the way the agent loop does, without schema validation. */
    private suspend fun AgentTool.run(arguments: Map<String, Any?> = emptyMap()): String =
        execute(ToolCallContext("call_0", AgentArgs(arguments)) {}).text

    private suspend fun error(tool: AgentTool, arguments: Map<String, Any?> = emptyMap()): Throwable? =
        assertThrows(Exception::class.java) { runBlocking { tool.run(arguments) } }

    private fun instant(text: String, zone: String): Long =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply { timeZone = TimeZone.getTimeZone(zone) }.parse(text).time

    @Test
    fun theDateTimeToolReportsTheDeviceZoneAndConversions() = runBlocking {
        // A Friday, 03:04:05 UTC: already afternoon in Sydney and early morning in Berlin.
        val now = { instant("2026-12-25 03:04:05", "UTC") }
        val tool = DateTimeTool.create(now) { TimeZone.getTimeZone("Australia/Sydney") }

        assertEquals(
            "Local time: 2026-12-25 14:04:05, Friday\nTime zone: Australia/Sydney (UTC+11:00)\nUnix time: ${now()}",
            tool.run(),
        )
        assertEquals(
            "Time there: 2026-12-25 04:04:05, Friday\nTime zone: Europe/Berlin (UTC+01:00)",
            tool.run(mapOf("timezone" to "Europe/Berlin")),
        )
        assertEquals(
            "Time there: 2026-12-25 03:04:05, Friday\nTime zone: UTC (UTC+00:00)",
            tool.run(mapOf("timezone" to "UTC")),
        )
    }

    @Test
    fun daylightSavingAndUnknownZonesAreHandled() = runBlocking {
        // In July Sydney is on AEST (UTC+10) and Berlin on CEST (UTC+2).
        val tool = DateTimeTool.create({ instant("2026-07-01 03:04:05", "UTC") }) { TimeZone.getTimeZone("Australia/Sydney") }

        assertEquals(
            "Time there: 2026-07-01 05:04:05, Wednesday\nTime zone: Europe/Berlin (UTC+02:00)",
            tool.run(mapOf("timezone" to "Europe/Berlin")),
        )

        val error = error(tool, mapOf("timezone" to "Mars/Olympus_Mons"))
        assertEquals(
            "Unknown time zone \"Mars/Olympus_Mons\". Use an IANA name such as \"Asia/Tokyo\", or \"UTC\".",
            (error as AgentArgError).message,
        )
    }

    @Test
    fun theCalculatorToolReturnsExactResultsAndReadableErrors() = runBlocking {
        assertEquals("5", CalculatorTool.tool.run(mapOf("expression" to "(2 + 3) * 10 / 10")))
        assertEquals("0.5", CalculatorTool.tool.run(mapOf("expression" to "sin(pi / 6)")))

        assertEquals("The result is not a finite number", (error(CalculatorTool.tool, mapOf("expression" to "1/0")) as Calculator.Syntax).message)
        assertEquals("Unexpected character '='", (error(CalculatorTool.tool, mapOf("expression" to "2 = 2")) as Calculator.Syntax).message)
        assertEquals("Argument \"expression\" must be a string", (error(CalculatorTool.tool) as AgentArgError).message)
    }

    @Test
    fun plainChatGetsTheLookupToolsInAStableOrder() {
        val environment = AgentToolEnvironment(fakeHttp { throw AssertionError("building tools makes no request") })

        val tools = DefaultTools.chat(environment)

        assertEquals(listOf("get_datetime", "calculator", "web_search", "fetch_url"), tools.map { it.name })
        // Every schema is an object whose arguments the model cannot pad with invented names.
        for (tool in tools) {
            assertEquals(tool.name, "object", tool.schema["type"])
            assertEquals(tool.name, false, tool.schema["additionalProperties"])
        }
    }
}

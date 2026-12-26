package com.mobiinfer.demo.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class ToolCallTextTest {

    @Test
    fun argumentsAreOnePerLineAndStringsAreShownBare() {
        assertEquals(
            "query = osaka weather\ncount = 5\nratio = 0.5\nfresh = true\nmissing = null\nfilter = {\"after\":\"2026-01-01\"}",
            ToolCallText.arguments(
                """{"query":"osaka weather","count":5,"ratio":0.5,"fresh":true,"missing":null,"filter":{"after":"2026-01-01"}}"""
            ),
        )
        // A call without arguments has nothing to show; the model often writes nothing at all.
        assertEquals("", ToolCallText.arguments(""))
        assertEquals("", ToolCallText.arguments("{}"))
    }

    @Test
    fun aTraceSaysWhatWasCalledAndHowItWent() {
        assertEquals(
            "[web_search(query: osaka weather) -> 1200 characters]",
            ToolCallText.trace("web_search", """{"query":"osaka weather"}""", "x".repeat(1200), isError = false),
        )
        assertEquals(
            "[fetch_url(url: https://example.com/a) -> failed: HTTP 404 Not found]",
            ToolCallText.trace("fetch_url", """{"url":"https://example.com/a"}""", "HTTP 404\nNot   found", isError = true),
        )
        assertEquals("[calculator(expression: 1+1) -> no result]", ToolCallText.trace("calculator", """{"expression":"1+1"}""", null, false))
        assertEquals("[get_datetime() -> 2 characters]", ToolCallText.trace("get_datetime", "", "ok", false))
    }

    @Test
    fun longArgumentsAndErrorsAreClippedWithAnEllipsis() {
        assertEquals(
            "[fetch_url(url: ${"y".repeat(59)}…) -> 2 characters]",
            ToolCallText.trace("fetch_url", AgentJson.write(mapOf("url" to "y".repeat(100))), "ok", false),
        )
        assertEquals(
            "[web_search() -> failed: ${"e".repeat(159)}…]",
            ToolCallText.trace("web_search", "{}", "e".repeat(400), true),
        )
        // Exactly at the limit nothing is cut.
        val sixty = "z".repeat(60)
        assertEquals("[t(x: $sixty) -> 1 characters]", ToolCallText.trace("t", AgentJson.write(mapOf("x" to sixty)), "r", false))
    }

    @Test
    fun argumentsThatAreNotAnObjectAreShownAsTheModelWroteThem() {
        assertEquals("{broken", ToolCallText.arguments("{broken"))
        assertEquals("[t() -> 2 characters]", ToolCallText.trace("t", "{broken", "ok", false))
    }

    @Test
    fun oneLineCollapsesAllWhitespace() {
        assertEquals("a b c", ToolCallText.oneLine("  a \n\t b  \nc "))
        assertEquals("", ToolCallText.oneLine(" \n "))
    }
}

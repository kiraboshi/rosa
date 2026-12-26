package com.mobiinfer.demo.agent

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class BraveSearchTest {

    private val key = "BSA-test-key-123"

    private fun brave(fake: FakeHttp, apiKey: String? = key) = BraveSearch(AgentHttp(fake, openGuard())) { apiKey }

    private val resultsJson =
        """{"query":{"original":"pythn","altered":"python","show_spelling_correction":true},"web":{"results":[{"type":"search_result","title":"Welcome to Python.org","url":"https://www.python.org/","description":"The official home of the <b>Python</b> programming language","age":"January 1, 2024"},{"type":"search_result","title":"No url"},{"type":"search_result","title":"Bad scheme","url":"ftp://x/"},{"type":"search_result","title":"","url":"https://empty.example","description":""}]}}"""

    @Test
    fun resultsAreParsedAndTheKeyTravelsOnlyInItsHeader() = runBlocking {
        val fake = FakeHttp { request -> ok(request, resultsJson, "Content-Type" to "application/json") }

        val outcome = brave(fake).search(" pythn ", count = 3, freshness = "py", offset = 2)

        assertEquals("python", outcome.correctedQuery)
        assertEquals(listOf("https://www.python.org/", "https://empty.example"), outcome.results.map { it.url })
        assertEquals("The official home of the <b>Python</b> programming language", outcome.results[0].description)
        val request = fake.requests.single()
        assertEquals("api.search.brave.com", request.url.host)
        assertEquals("https", request.url.scheme)
        assertEquals("/res/v1/web/search", request.url.encodedPath)
        assertEquals(key, request.header("X-Subscription-Token"))
        assertEquals("application/json", request.header("Accept"))
        assertEquals("pythn", request.url.queryParameter("q"))
        assertEquals("3", request.url.queryParameter("count"))
        assertEquals("py", request.url.queryParameter("freshness"))
        assertEquals("2", request.url.queryParameter("offset"))
        // Plain descriptions: no markup around the matched words.
        assertEquals("0", request.url.queryParameter("text_decorations"))
    }

    @Test
    fun resultsWithoutASpellingCorrectionKeepTheOriginalQuery() = runBlocking {
        val plain = """{"query":{"original":"kotlin","show_spelling_correction":false},"web":{"results":[]}}"""
        val outcome = brave(FakeHttp { ok(it, plain) }).search("kotlin")

        assertNull(outcome.correctedQuery)
        assertTrue(outcome.results.isEmpty())
    }

    @Test
    fun withoutAKeyTheToolSaysHowToSetOne() {
        val tool = WebSearchTool(brave(FakeHttp { throw AssertionError("no request without a key") }, apiKey = null)).tool

        val error = assertThrows(BraveSearch.NotConfigured::class.java) {
            runBlocking { tool.execute(ToolCallContext("call_0", AgentArgs(mapOf("query" to "kotlin"))) {}) }
        }

        assertEquals(
            "Web search is not set up yet: the user has to add a Brave Search API key in the app's settings.",
            error.message,
        )
    }

    @Test
    fun failuresAreExplainedWithoutLeakingTheKey() {
        fun failure(code: Int, body: String): String? = assertThrows(IOException::class.java) {
            runBlocking { brave(FakeHttp { status(it, code, body) }).search("x") }
        }.message

        assertEquals("Web search failed: Brave rejected the API key", failure(401, ""))
        assertEquals("Web search failed: the Brave Search plan's limit was reached", failure(402, ""))
        assertEquals(
            "Web search failed: Brave rejected the request as invalid (count out of range)",
            failure(422, """{"message":"count out of range"}"""),
        )
        assertEquals(
            "Web search failed: Brave is rate limiting this key; wait a second before searching again",
            failure(429, ""),
        )
        assertEquals("Web search failed: Brave answered with HTTP 503", failure(503, "not json"))
        assertEquals("Web search failed: Brave answered with HTTP 500", failure(500, "not json"))

        // Whatever the body says, the key is not repeated back to the model.
        val leaky = failure(500, """{"message":"token $key is wrong"}""")!!
        assertFalse(leaky, leaky.contains(key))
        assertEquals("Web search failed: Brave answered with HTTP 500 (token *** is wrong)", leaky)
    }

    @Test
    fun unusableRepliesAreErrors() {
        fun failure(body: String): String? = assertThrows(IOException::class.java) {
            runBlocking { brave(FakeHttp { ok(it, body) }).search("x") }
        }.message

        // What came back is in the message, so that the cause can be told from it; the first evening's searches all failed as this.
        assertEquals("Brave answered HTTP 200 with something that is not JSON; it starts: <html>503</html>", failure("<html>503</html>"))
        assertEquals("Brave answered HTTP 200 with something that is not JSON; the answer was empty", failure(""))
        assertEquals("Brave answered HTTP 200 with something that is not JSON; it starts: [1,2,3]", failure("[1,2,3]"))
    }

    @Test
    fun badSearchTermsAreRejectedBeforeAnyRequest() {
        val fake = FakeHttp { throw AssertionError("no request expected") }
        val search = brave(fake)

        assertThrows(IllegalArgumentException::class.java) { runBlocking { search.search("   ") } }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { search.search("x".repeat(401)) } }
        assertTrue(fake.requests.isEmpty())
    }

    @Test
    fun theToolFormatsResultsForTheModel() = runBlocking {
        val tool = WebSearchTool(brave(FakeHttp { ok(it, resultsJson) })).tool

        val result = tool.execute(ToolCallContext("call_0", AgentArgs(mapOf("query" to "pythn"))) {})
        val text = result.text

        assertEquals(
            "Results for \"python\" (spelling corrected):\n" +
                "\n" +
                "1. Welcome to Python.org\n" +
                "   https://www.python.org/\n" +
                "   The official home of the <b>Python</b> programming language\n" +
                "2. https://empty.example\n" +
                "   https://empty.example",
            text,
        )
        // A panel that asks gets the same results as data; a result without a usable link is left out there too.
        assertEquals(
            listOf(
                mapOf("title" to "Welcome to Python.org", "url" to "https://www.python.org/", "description" to "The official home of the <b>Python</b> programming language"),
                mapOf("title" to "", "url" to "https://empty.example", "description" to ""),
            ),
            result.details,
        )
    }

    @Test
    fun longDescriptionsAreShortenedAndNoResultsAreSaid() = runBlocking {
        val long = "word ".repeat(200)
        val json = """{"web":{"results":[{"title":"T","url":"https://a.example/","description":"$long"}]}}"""
        val none = """{"web":{"results":[]}}"""
        val tool = WebSearchTool(brave(FakeHttp { ok(it, if (it.url.queryParameter("q") == "none") none else json) })).tool

        val text = tool.execute(ToolCallContext("call_0", AgentArgs(mapOf("query" to "t"))) {}).text
        val description = text.lineSequence().last().trim()
        // 400 characters, less the space that ended the cut.
        assertEquals(399, description.length)
        assertTrue(description, description.startsWith("word word") && description.endsWith("word"))
        assertEquals(
            "Results for \"none\":\n\nNo results found.",
            tool.execute(ToolCallContext("call_1", AgentArgs(mapOf("query" to "none"))) {}).text,
        )
    }

    @Test
    fun searchesNeverRunSideBySide() {
        assertEquals(ToolExecutionMode.SEQUENTIAL, WebSearchTool(brave(FakeHttp { error("unused") })).tool.executionMode)
    }
}

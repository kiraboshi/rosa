package com.mobiinfer.demo.agent

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CompactorTest {

    /** Answers summary requests from a script and records every request. */
    private class Summarizer(private val summary: AgentMessage.Assistant) : AgentLlmClient {
        val requests = ArrayList<AgentLlmRequest>()

        override suspend fun stream(
            request: AgentLlmRequest,
            onDelta: suspend (AssistantDelta, AgentMessage.Assistant) -> Unit,
        ): AgentMessage.Assistant {
            requests += request
            return summary
        }
    }

    private val good = AgentMessage.Assistant(content = listOf(ContentBlock.Text("## Goal\nFinish the report.")))

    // Every character is a token, so the arithmetic can be followed.
    private fun compactor(
        window: Int,
        reserve: Int = Compactor.Config.defaultReserve(window),
        keepRecent: Int = window / Compactor.Config.DEFAULT_KEEP_FRACTION,
        summary: AgentMessage.Assistant = good,
    ) = Compactor(Summarizer(summary), Compactor.Config(window, reserve, keepRecent, estimateText = { it.length }))

    private fun user(text: String) = userMessage(text)
    private fun said(text: String, vararg calls: ContentBlock.ToolCall) = AgentMessage.Assistant(listOf(ContentBlock.Text(text)) + calls)
    private fun result(id: String, text: String, error: Boolean = false) =
        AgentMessage.ToolResult(id, "fetch_url", toolResultText(text), error)

    private fun eightMessages() = listOf(
        user("a".repeat(10)),
        said("b".repeat(100), ContentBlock.ToolCall("c1", "web_search", """{"query":"x"}""")),
        result("c1", "r".repeat(50)),
        user("c".repeat(300)),
        said("d".repeat(20)),
        result("c2", "s".repeat(20)),
        user("e".repeat(5)),
        said("f".repeat(5)),
    )

    @Test
    fun reserveAndRecentWindowScaleWithTheContext() {
        val small = Compactor.Config(4096)
        assertEquals(2048, small.reserve)
        assertEquals(1024, small.keepRecent)
        val onDevice = Compactor.Config(16384)
        assertEquals(2048, onDevice.reserve)
        assertEquals(4096, onDevice.keepRecent)
        val large = Compactor.Config(65536)
        assertEquals(8192, large.reserve)
        assertEquals(16384, large.keepRecent)
    }

    @Test
    fun compactionIsNeededWhenNoRoomIsLeftForAnAnswer() {
        val compactor = compactor(window = 1000, reserve = 200)
        assertFalse(compactor.isNeeded(799))
        assertTrue(compactor.isNeeded(801))
    }

    @Test
    fun theCutFallsWhereAUserTurnStartsAfterTheRecentPart() {
        val compactor = compactor(window = 1000, reserve = 200, keepRecent = 100)

        // Walking back past 100 tokens ends inside the third turn; the cut is that turn's user message.
        assertEquals(3, compactor.cutPoint(eightMessages()))
        // Everything is recent: nothing older to summarize.
        assertEquals(-1, compactor.cutPoint(eightMessages().take(2)))
    }

    @Test
    fun aSingleTurnIsNeverCutBetweenACallAndItsResult() {
        val compactor = compactor(window = 1000, reserve = 200, keepRecent = 10)
        val oneTurn = listOf(
            user("go"),
            said("looking", ContentBlock.ToolCall("c1", "fetch_url", """{"url":"https://a.b/"}""")),
            result("c1", "page"),
            said("done"),
        )

        assertEquals(-1, compactor.cutPoint(oneTurn))
        // Even when the old turns end in an unanswered prompt, the cut is that prompt.
        val withOpenPrompt = eightMessages().dropLast(2) + user("and now")
        assertEquals(6, compactor.cutPoint(withOpenPrompt))
    }

    @Test
    fun theOlderTurnsGiveWayToTheModelsOwnSummary() = runBlocking {
        val summarizer = Summarizer(good)
        val compactor = Compactor(summarizer, Compactor.Config(1000, 200, 100, estimateText = { it.length }))

        val outcome = compactor.compact(eightMessages())!!

        assertEquals("## Goal\nFinish the report.", outcome.summary)
        assertEquals(Compactor.SUMMARISED_NOTE, outcome.note)
        assertEquals(6, outcome.messages.size)
        val head = outcome.messages[0] as AgentMessage.User
        assertTrue(head.text, head.text.startsWith("<summary>\n## Goal\nFinish the report.\n</summary>"))
        assertTrue(head.text.contains("Continue as if it had happened"))
        assertEquals("c".repeat(300), (outcome.messages[1] as AgentMessage.User).text)
        assertEquals("f".repeat(5), (outcome.messages.last() as AgentMessage.Assistant).text)

        // One request, without tools, carrying the older turns as text.
        val request = summarizer.requests.single()
        assertTrue(request.tools.isEmpty())
        assertTrue(request.systemPrompt.startsWith("You summarise the older part of a conversation"))
        val shown = (request.messages.single() as AgentMessage.User).text
        assertTrue(shown, shown.contains("User: aaaaaaaaaa"))
        assertTrue(shown, shown.contains("Assistant called web_search with {\"query\":\"x\"}"))
        assertTrue(shown, shown.contains("fetch_url returned: ${"r".repeat(50)}"))
        assertFalse(shown, shown.contains("User: ccccc"))
    }

    @Test
    fun aSummaryThatFailsLeavesTheConversationAsItIs() = runBlocking {
        val messages = eightMessages()
        val failed = AgentMessage.Assistant(stopReason = StopReason.ERROR, errorMessage = "engine gone")
        assertNull(compactor(window = 1000, reserve = 200, keepRecent = 100, summary = failed).compact(messages))
        val empty = AgentMessage.Assistant(content = listOf(ContentBlock.Text("   ")))
        assertNull(compactor(window = 1000, reserve = 200, keepRecent = 100, summary = empty).compact(messages))
    }

    @Test
    fun oneTurnWithResultsTooBigHasTheLargestCutBackUntilTheyFit() = runBlocking {
        val prompt = user("a".repeat(10))
        val call = said("b".repeat(20))
        val wide = result("c1", "x".repeat(600))
        val narrow = result("c2", "y".repeat(400))
        val compactor = compactor(window = 1000, reserve = 200, keepRecent = 100)

        val outcome = compactor.compact(listOf(prompt, call, wide, narrow))!!

        assertNull(outcome.summary)
        assertEquals(Compactor.CUT_NOTE, outcome.note)
        assertSame(prompt, outcome.messages[0])
        assertSame(call, outcome.messages[1])
        val cutWide = outcome.messages[2] as AgentMessage.ToolResult
        val cutNarrow = outcome.messages[3] as AgentMessage.ToolResult
        assertTrue(cutWide.text.startsWith("xxx"))
        assertTrue(cutWide.text.contains("[Cut from 600 to 300 characters to fit the context.]"))
        assertTrue(cutNarrow.text.contains("[Cut from 400 to 200 characters to fit the context.]"))
        assertFalse(compactor.isNeeded(compactor.estimateTokens(outcome.messages)))
        // Nothing to do when it already fits, and nothing to cut when only the words are long.
        assertNull(compactor.compact(listOf(prompt, call, result("c1", "short"))))
        assertNull(compactor.compact(listOf(user("a".repeat(1500)), call)))
    }

    @Test
    fun overflowErrorsAreToldApartFromOtherFailures() {
        assertTrue(Compactor.looksLikeOverflow("""HTTP 400: {"error":{"code":400,"message":"the request exceeds the available context size, try increasing it"}}"""))
        assertTrue(Compactor.looksLikeOverflow("Context length exceeded: 17000 > 16384"))
        assertTrue(Compactor.looksLikeOverflow("KV cache is full"))
        assertFalse(Compactor.looksLikeOverflow("Connection refused"))
        assertFalse(Compactor.looksLikeOverflow("Brave rejected the API key"))
        assertFalse(Compactor.looksLikeOverflow(null))
    }

    @Test
    fun theTextShownToTheSummarizerKeepsOnlyTheStartOfLongResults() {
        val rendered = compactor(1000).render(
            listOf(
                said("", ContentBlock.ToolCall("c1", "fetch_url", """{"url":"https://a.b/${"p".repeat(400)}"}""")),
                result("c1", "z".repeat(2000), error = true),
            )
        )

        assertTrue(rendered.contains("Assistant called fetch_url with "))
        assertEquals(300, rendered.lineSequence().first().length - "Assistant called fetch_url with ".length)
        assertTrue(rendered.contains("fetch_url failed: ${"z".repeat(500)}"))
        assertFalse(rendered.contains("z".repeat(501)))
    }

    @Test
    fun tokenEstimatesCountWordsCallsAndResults() {
        val compactor = compactor(1000)

        assertEquals(12, compactor.estimateTokens(user("hello there!")))
        val assistant = AgentMessage.Assistant(
            listOf(
                ContentBlock.Thinking("think"),
                ContentBlock.Text("answer"),
                ContentBlock.ToolCall("c1", "web_search", """{"q":"x"}"""),
            )
        )
        assertEquals(5 + 6 + 9 + 16, compactor.estimateTokens(assistant))
        assertEquals(4 + 16, compactor.estimateTokens(result("c1", "page")))
        assertEquals(compactor.estimateTokens(assistant) + 20, compactor.estimateTokens(listOf(assistant, result("c1", "page"))))
    }
}

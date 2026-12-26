package com.mobiinfer.demo.agent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The runtime's part of the first build: a repeated failure, a typed answer, a prompt that changes. */
class AgentRuntimeTrustTest {

    /** A model whose turns come from a script; the requests are kept for assertions. */
    private class Scripted(private val turn: suspend (Int) -> AgentMessage.Assistant) : AgentLlmClient {
        val requests = ArrayList<AgentLlmRequest>()
        override suspend fun stream(request: AgentLlmRequest, onDelta: suspend (AssistantDelta, AgentMessage.Assistant) -> Unit): AgentMessage.Assistant {
            requests += request
            return turn(requests.size)
        }
    }

    private val noArgs = """{"type":"object","properties":{}}"""

    private lateinit var scope: CoroutineScope

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun lookingAt(name: String) =
        AgentMessage.Assistant(listOf(ContentBlock.ToolCall("c-$name", name, "{}")), stopReason = StopReason.TOOL_USE)

    private fun answer(text: String) = AgentMessage.Assistant(listOf(ContentBlock.Text(text)))

    private fun lastResult(request: AgentLlmRequest): String = (request.messages.last() as AgentMessage.ToolResult).text

    private fun AgentRuntime.awaitEnd() = runBlocking {
        withTimeout(15_000) { while (isRunning) delay(5) }
    }

    @Test
    fun aToolThatFailsTheSameWayThreeTimesIsSaidToBeHopeless() {
        val boom = AgentTool("boom", "Boom", "Fails", noArgs) { throw IllegalStateException("no way through") }
        val llm = Scripted { index -> if (index <= 4) lookingAt("boom") else answer("I will stop trying.") }
        scope = CoroutineScope(Job() + Dispatchers.Default)
        val runtime = AgentRuntime(llm, scope, { listOf(boom) }, { "be brief" })

        runtime.start(emptyList(), userMessage("go"), "c-1")
        runtime.awaitEnd()

        assertEquals("no way through", lastResult(llm.requests[1]))
        assertEquals("no way through", lastResult(llm.requests[2]))
        assertTrue(lastResult(llm.requests[3]).startsWith("no way through\n\n[boom has failed 3 times in this run with this same error, so trying it again will not help."))
        assertTrue(lastResult(llm.requests[4]).contains("failed 4 times"))
    }

    @Test
    fun textTypedWhileAQuestionIsOpenAnswersItInsteadOfSteering() {
        val questions = OpenQuestions()
        val asked = CompletableDeferred<Unit>()
        val screen = CompletableDeferred<String?>()
        var dismissed = 0
        val ask = AgentTool("ask", "Ask", "Asks the user", noArgs) {
            val got = questions.ask({ asked.complete(Unit); screen.await() }) { dismissed++ }
            AgentToolResult.text("the user said: $got")
        }
        val llm = Scripted { index -> if (index == 1) lookingAt("ask") else answer("Blue it is.") }
        scope = CoroutineScope(Job() + Dispatchers.Default)
        val runtime = AgentRuntime(llm, scope, { listOf(ask) }, { "be brief" }, questions = questions)

        runtime.start(emptyList(), userMessage("what colour?"), "c-2")
        runBlocking { withTimeout(15_000) { asked.await() } }
        assertTrue(runtime.steer("blue"))
        runtime.awaitEnd()

        assertEquals("the user said: blue", lastResult(llm.requests[1]))
        // Two turns only: the typed text was the answer, not a third prompt.
        assertEquals(2, llm.requests.size)
        assertEquals(1, dismissed)
    }

    @Test
    fun aRulesOwnSteerDoesNotAnswerTheQuestion() {
        val questions = OpenQuestions()
        val asked = CompletableDeferred<Unit>()
        val answered = CompletableDeferred<String>()
        val screen = CompletableDeferred<String?>()
        val ask = AgentTool("ask", "Ask", "Asks the user", noArgs) {
            val got = questions.ask({ asked.complete(Unit); screen.await() }) {}
            answered.complete(got.orEmpty())
            AgentToolResult.text("the user said: $got")
        }
        val llm = Scripted { index -> if (index == 1) lookingAt("ask") else answer("Done.") }
        scope = CoroutineScope(Job() + Dispatchers.Default)
        val runtime = AgentRuntime(llm, scope, { listOf(ask) }, { "be brief" }, questions = questions)

        runtime.start(emptyList(), userMessage("go"), "c-3")
        runBlocking { withTimeout(15_000) { asked.await() } }
        // A rule steers the run: its text is a steering, not the user's answer.
        assertTrue(runtime.steer("from a rule", byDecision = true))
        assertTrue(runtime.isRunning)
        assertTrue(questions.answer("red"))
        assertEquals("red", runBlocking { withTimeout(15_000) { answered.await() } })
        runtime.awaitEnd()
    }

    @Test
    fun thePromptIsRebuiltForTheNextTurnOnlyWhenItChanged() {
        val echo = AgentTool("echo", "Echo", "Returns its text", noArgs) { AgentToolResult.text("hi") }
        for (changed in listOf(false, true)) {
            var built = 0
            val llm = Scripted { index -> if (index == 1) lookingAt("echo") else answer("Done.") }
            scope = CoroutineScope(Job() + Dispatchers.Default)
            val runtime = AgentRuntime(llm, scope, { listOf(echo) }, { "prompt ${++built}" }, promptChanged = { changed })
            runtime.start(emptyList(), userMessage("go"), "c-4")
            runtime.awaitEnd()
            assertEquals("prompt 1", llm.requests[0].systemPrompt)
            assertEquals(if (changed) "prompt 2" else "prompt 1", llm.requests[1].systemPrompt)
            scope.cancel()
        }
    }
}

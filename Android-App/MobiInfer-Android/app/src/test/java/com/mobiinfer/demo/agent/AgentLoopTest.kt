package com.mobiinfer.demo.agent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class AgentLoopTest {

    private companion object {
        const val NO_ARGS = """{"type":"object","properties":{}}"""
        const val TEXT_ARG = """{"type":"object","required":["text"],"properties":{"text":{"type":"string"}}}"""
    }

    /** Replays scripted assistant messages as deltas and records every request. */
    private class ScriptedLlm(vararg script: AgentMessage.Assistant) : AgentLlmClient {
        private val remaining = ArrayDeque(script.toList())
        val requests = ArrayList<AgentLlmRequest>()

        override suspend fun stream(
            request: AgentLlmRequest,
            onDelta: suspend (AssistantDelta, AgentMessage.Assistant) -> Unit,
        ): AgentMessage.Assistant {
            requests += request
            val message = remaining.removeFirstOrNull() ?: answer("done")
            val partial = ArrayList<ContentBlock>()
            for (block in message.content) {
                partial += block
                val delta = when (block) {
                    is ContentBlock.Text -> AssistantDelta.Text(block.text)
                    is ContentBlock.Thinking -> AssistantDelta.Thinking(block.thinking)
                    is ContentBlock.ToolCall -> AssistantDelta.ToolCall(partial.size - 1, block.id, block.name, block.arguments)
                    is ContentBlock.Image -> continue
                }
                onDelta(delta, message.copy(content = partial.toList()))
            }
            return message
        }
    }

    /** Streams one delta, then hangs until cancelled. */
    private class StallingLlm : AgentLlmClient {
        override suspend fun stream(
            request: AgentLlmRequest,
            onDelta: suspend (AssistantDelta, AgentMessage.Assistant) -> Unit,
        ): AgentMessage.Assistant {
            onDelta(
                AssistantDelta.Text("partial"),
                AgentMessage.Assistant(content = listOf(ContentBlock.Text("partial"))),
            )
            awaitCancellation()
        }
    }

    private class Recorder {
        val events: MutableList<AgentEvent> = Collections.synchronizedList(ArrayList())
        val names: List<String> get() = synchronized(events) { events.map { it::class.simpleName!! } }

        suspend fun emit(event: AgentEvent) {
            events += event
        }

        inline fun <reified T : AgentEvent> ofType(): List<T> = synchronized(events) { events.filterIsInstance<T>() }

        /** Waits until [condition] holds on the events collected so far. */
        suspend fun awaitUntil(condition: (List<AgentEvent>) -> Boolean) {
            withTimeout(5_000) {
                while (!synchronized(events) { condition(events) }) delay(10)
            }
        }
    }

    private val echo = AgentTool("echo", "Echo", "Returns its text", TEXT_ARG) { AgentToolResult.text(args.string("text")) }

    private val hanging = AgentTool("hang", "Hang", "Never returns", NO_ARGS) { awaitCancellation() }

    @Test
    fun plainAnswerIsOneTurnAndTheRunClosesCleanly() = runBlocking {
        val llm = ScriptedLlm(answer("Hello"))
        val recorder = Recorder()
        val loop = AgentLoop(llm)
        val prompt = userMessage("hi")

        val produced = loop.run(listOf(prompt), context(listOf(echo)), recorder::emit)

        assertEquals(prompt, produced[0])
        val reply = produced[1] as AgentMessage.Assistant
        assertEquals("Hello", reply.text)
        assertEquals(StopReason.STOP, reply.stopReason)
        assertEquals(
            listOf(
                "AgentStart", "TurnStart",
                "MessageStart", "MessageEnd", // prompt
                "MessageStart", "MessageUpdate", "MessageEnd", // assistant
                "TurnEnd", "AgentEnd",
            ),
            recorder.names,
        )
        assertEquals(1, llm.requests.size)
        assertEquals("system", llm.requests[0].systemPrompt)
        assertEquals(listOf(prompt), llm.requests[0].messages)
        assertFalse(loop.isRunning)
    }

    @Test
    fun toolResultsAreFedBackToTheModelBeforeTheAnswer() = runBlocking {
        val toolCall = call("c1", "echo", """{"text":"ping"}""")
        val llm = ScriptedLlm(toolTurn(toolCall), answer("pong"))
        val recorder = Recorder()
        val context = context(listOf(echo))
        val prompt = userMessage("hi")

        val produced = AgentLoop(llm).run(listOf(prompt), context, recorder::emit)

        assertEquals(2, llm.requests.size)
        val secondRequest = llm.requests[1].messages
        assertEquals(listOf("user", "assistant", "toolResult"), secondRequest.map { it.role })
        assertEquals(listOf(toolCall), (secondRequest[1] as AgentMessage.Assistant).toolCalls)
        val fedBack = secondRequest[2] as AgentMessage.ToolResult
        assertEquals("c1", fedBack.toolCallId)
        assertEquals("echo", fedBack.toolName)
        assertEquals("ping", fedBack.text)
        assertFalse(fedBack.isError)
        // The transcript keeps every message of the run.
        assertEquals(4, produced.size)
        assertEquals(4, context.messages.size)
        assertEquals(listOf("c1"), recorder.ofType<AgentEvent.ToolExecutionStart>().map { it.toolCallId })
        assertEquals("ping", recorder.ofType<AgentEvent.ToolExecutionEnd>().single().result.text)
    }

    @Test
    fun invalidArgumentsNeverReachTheTool() = runBlocking {
        val executions = AtomicInteger()
        val tool = AgentTool(
            "add", "Add", "Adds",
            """{"type":"object","required":["a","b"],"properties":{"a":{"type":"integer"},"b":{"type":"integer"}}}""",
        ) {
            executions.incrementAndGet()
            AgentToolResult.text((args.int("a") + args.int("b")).toString())
        }
        val llm = ScriptedLlm(toolTurn(call("c1", "add", """{"a":"two","b":2}""")), answer("ok"))

        AgentLoop(llm).run(listOf(userMessage("hi")), context(listOf(tool)), Recorder()::emit)

        assertEquals(0, executions.get())
        val result = llm.requests[1].messages[2] as AgentMessage.ToolResult
        assertTrue(result.isError)
        assertEquals("Invalid arguments for add: arguments.a: expected integer, got a string", result.text)
    }

    @Test
    fun unknownToolAndThrowingToolBecomeErrorResults() = runBlocking {
        val boom = AgentTool("boom", "Boom", "Throws", NO_ARGS) { error("disk on fire") }
        val llm = ScriptedLlm(toolTurn(call("c1", "nope", "{}"), call("c2", "boom", "{}")), answer("ok"))

        AgentLoop(llm).run(listOf(userMessage("hi")), context(listOf(boom)), Recorder()::emit)

        val results = llm.requests[1].messages.drop(2).map { it as AgentMessage.ToolResult }
        assertEquals(listOf("c1", "c2"), results.map { it.toolCallId })
        assertTrue(results.all { it.isError })
        assertEquals("Tool nope not found", results[0].text)
        assertEquals("disk on fire", results[1].text)
    }

    @Test
    fun toolCallsFromOneMessageRunInParallel() = runBlocking {
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        // Each tool waits for the other to start: only a concurrent batch finishes.
        val a = AgentTool("a", "A", "Waits for b", NO_ARGS) {
            first.complete(Unit)
            second.await()
            AgentToolResult.text("a")
        }
        val b = AgentTool("b", "B", "Waits for a", NO_ARGS) {
            second.complete(Unit)
            first.await()
            AgentToolResult.text("b")
        }
        val llm = ScriptedLlm(toolTurn(call("c1", "a", "{}"), call("c2", "b", "{}")), answer("ok"))

        withTimeout(5_000) {
            AgentLoop(llm).run(listOf(userMessage("hi")), context(listOf(a, b)), Recorder()::emit)
        }

        val results = llm.requests[1].messages.drop(2).map { it as AgentMessage.ToolResult }
        assertEquals(listOf("a", "b"), results.map { it.text })
    }

    @Test
    fun sequentialModeRunsCallsOneAfterAnother() = runBlocking {
        val trace = Collections.synchronizedList(ArrayList<String>())
        val a = AgentTool("a", "A", "A", NO_ARGS) { trace += "a enter"; AgentToolResult.text("a").also { trace += "a exit" } }
        val b = AgentTool("b", "B", "B", NO_ARGS) { trace += "b enter"; AgentToolResult.text("b").also { trace += "b exit" } }
        val llm = ScriptedLlm(toolTurn(call("c1", "a", "{}"), call("c2", "b", "{}")), answer("ok"))

        val loop = AgentLoop(llm, AgentLoopConfig(toolExecution = ToolExecutionMode.SEQUENTIAL))
        loop.run(listOf(userMessage("hi")), context(listOf(a, b)), Recorder()::emit)

        assertEquals(listOf("a enter", "a exit", "b enter", "b exit"), trace.toList())
    }

    @Test
    fun aSequentialToolMakesTheWholeBatchSequential() = runBlocking {
        val trace = Collections.synchronizedList(ArrayList<String>())
        val a = AgentTool("a", "A", "A", NO_ARGS) { trace += "a enter"; AgentToolResult.text("a").also { trace += "a exit" } }
        val b = AgentTool("b", "B", "B", NO_ARGS, executionMode = ToolExecutionMode.SEQUENTIAL) {
            trace += "b enter"
            AgentToolResult.text("b").also { trace += "b exit" }
        }
        val llm = ScriptedLlm(toolTurn(call("c1", "a", "{}"), call("c2", "b", "{}")), answer("ok"))

        AgentLoop(llm).run(listOf(userMessage("hi")), context(listOf(a, b)), Recorder()::emit)

        assertEquals(listOf("a enter", "a exit", "b enter", "b exit"), trace.toList())
    }

    @Test
    fun beforeToolCallCanRefuseACallAndAfterToolCallCanRewriteItsResult() = runBlocking {
        val executions = Collections.synchronizedList(ArrayList<String>())
        val tool = AgentTool("echo", "Echo", "Echo", TEXT_ARG) {
            executions += args.string("text")
            AgentToolResult.text(args.string("text"))
        }
        val loop = AgentLoop(
            ScriptedLlm(toolTurn(call("c1", "echo", """{"text":"x"}"""), call("c2", "echo", """{"text":"y"}""")), answer("ok")),
            AgentLoopConfig(
                beforeToolCall = { context ->
                    if (context.args["text"] == "x") BeforeToolCallResult(block = true, reason = "x is not allowed") else null
                },
                afterToolCall = { context ->
                    if (context.args["text"] == "y") AfterToolCallResult(content = toolResultText("rewritten")) else null
                },
            ),
        )
        val recorder = Recorder()

        loop.run(listOf(userMessage("hi")), context(listOf(tool)), recorder::emit)

        assertEquals(listOf("y"), executions.toList())
        val end = recorder.events.last() as AgentEvent.AgentEnd
        val refused = end.messages[2] as AgentMessage.ToolResult
        assertTrue(refused.isError)
        assertEquals("x is not allowed", refused.text)
        val rewritten = end.messages[3] as AgentMessage.ToolResult
        assertFalse(rewritten.isError)
        assertEquals("rewritten", rewritten.text)
    }

    @Test
    fun steeringTypedDuringATurnArrivesAfterItsToolCalls() = runBlocking {
        val late = listOf(userMessage("actually, use blue"))
        var polls = 0
        val llm = ScriptedLlm(toolTurn(call("c1", "echo", """{"text":"first"}""")), answer("blue it is"))
        val loop = AgentLoop(
            llm,
            AgentLoopConfig(steeringMessages = {
                // Nothing is queued when the run starts; the message arrives while the tool runs.
                if (polls++ == 1) late else emptyList()
            }),
        )
        val recorder = Recorder()

        loop.run(listOf(userMessage("hi")), context(listOf(echo)), recorder::emit)

        // The in-flight tool call is not skipped; the message lands right after its result.
        assertEquals(listOf("user"), llm.requests[0].messages.map { it.role })
        val secondRequest = llm.requests[1].messages
        assertEquals(listOf("user", "assistant", "toolResult", "user"), secondRequest.map { it.role })
        assertEquals("actually, use blue", (secondRequest[3] as AgentMessage.User).text)
        assertEquals(2, recorder.ofType<AgentEvent.TurnStart>().size)
    }

    @Test
    fun steeringTypedBeforeTheRunStartsIsInjectedBeforeTheFirstModelCall() = runBlocking {
        val queued = listOf(userMessage("and use red"))
        var polls = 0
        val llm = ScriptedLlm(answer("red it is"))
        val loop = AgentLoop(llm, AgentLoopConfig(steeringMessages = { if (polls++ == 0) queued else emptyList() }))

        val produced = loop.run(listOf(userMessage("hi")), context(listOf(echo)), Recorder()::emit)

        assertEquals(listOf("user", "user"), llm.requests[0].messages.map { it.role })
        assertEquals("and use red", (llm.requests[0].messages[1] as AgentMessage.User).text)
        assertEquals(listOf("user", "user", "assistant"), produced.map { it.role })
        assertEquals(1, llm.requests.size)
    }

    @Test
    fun followUpMessagesOnlyRunOnceTheAgentWouldStop() = runBlocking {
        val followUps = ArrayDeque(listOf(userMessage("and now this")))
        val llm = ScriptedLlm(answer("first answer"), answer("second answer"))
        val loop = AgentLoop(
            llm,
            AgentLoopConfig(followUpMessages = { if (followUps.isEmpty()) emptyList() else listOf(followUps.removeFirst()) }),
        )

        val produced = loop.run(listOf(userMessage("hi")), context(listOf(echo)), Recorder()::emit)

        assertEquals(2, llm.requests.size)
        assertEquals(listOf("user", "assistant", "user", "assistant"), produced.map { it.role })
    }

    @Test
    fun shouldStopAfterTurnEndsGracefullyOnceTheToolsAreDone() = runBlocking {
        val llm = ScriptedLlm(toolTurn(call("c1", "echo", """{"text":"one"}""")), answer("never requested"))
        val loop = AgentLoop(llm, AgentLoopConfig(shouldStopAfterTurn = { true }))

        val produced = loop.run(listOf(userMessage("hi")), context(listOf(echo)), Recorder()::emit)

        assertEquals(1, llm.requests.size)
        assertEquals(listOf("user", "assistant", "toolResult"), produced.map { it.role })
        assertFalse((produced[2] as AgentMessage.ToolResult).isError)
    }

    @Test
    fun prepareNextTurnReplacesWhatTheModelSees() = runBlocking {
        val llm = ScriptedLlm(toolTurn(call("c1", "echo", """{"text":"one"}""")), answer("ok"))
        val loop = AgentLoop(
            llm,
            AgentLoopConfig(prepareNextTurn = { turn ->
                // Compaction in miniature: keep only the last tool result.
                AgentLoopTurnUpdate(AgentContext("compact", ArrayList(turn.context.messages.takeLast(1)), turn.context.tools))
            }),
        )

        val produced = loop.run(listOf(userMessage("hi")), context(listOf(echo)), Recorder()::emit)

        assertEquals("compact", llm.requests[1].systemPrompt)
        assertEquals(listOf("toolResult"), llm.requests[1].messages.map { it.role })
        // The run's own message list is unaffected by the context swap.
        assertEquals(listOf("user", "assistant", "toolResult", "assistant"), produced.map { it.role })
    }

    @Test
    fun aModelErrorEndsTheRunWithoutToolCalls() = runBlocking {
        val llm = ScriptedLlm(AgentMessage.Assistant(stopReason = StopReason.ERROR, errorMessage = "context overflow"))
        val recorder = Recorder()

        val produced = AgentLoop(llm).run(listOf(userMessage("hi")), context(listOf(echo)), recorder::emit)

        assertEquals(listOf("user", "assistant"), produced.map { it.role })
        assertEquals(listOf("TurnEnd", "AgentEnd"), recorder.names.takeLast(2))
    }

    @Test
    fun everyToolAskingToTerminateEndsTheRunAfterTheBatch() = runBlocking {
        val stop = AgentTool("stop", "Stop", "Stops", NO_ARGS) { AgentToolResult.text("halted", terminate = true) }
        val llm = ScriptedLlm(toolTurn(call("c1", "stop", "{}"), call("c2", "stop", "{}")), answer("never requested"))

        val produced = AgentLoop(llm).run(listOf(userMessage("hi")), context(listOf(stop)), Recorder()::emit)

        assertEquals(1, llm.requests.size)
        assertEquals(4, produced.size)
    }

    @Test
    fun abortMidStreamKeepsThePartialAnswerAsAnAbortedTurn() = runBlocking {
        val loop = AgentLoop(StallingLlm())
        val recorder = Recorder()
        val job = launch(Dispatchers.Default) { loop.run(listOf(userMessage("hi")), context(listOf(echo)), recorder::emit) }
        recorder.awaitUntil { events -> events.any { it is AgentEvent.MessageUpdate } }
        assertTrue(loop.isRunning)

        loop.abort()
        withTimeout(5_000) { job.join() }

        assertEquals(
            listOf(
                "AgentStart", "TurnStart",
                "MessageStart", "MessageEnd",
                "MessageStart", "MessageUpdate", "MessageEnd",
                "TurnEnd", "AgentEnd",
            ),
            recorder.names,
        )
        val last = (recorder.events.last() as AgentEvent.AgentEnd).messages.last() as AgentMessage.Assistant
        assertEquals(StopReason.ABORTED, last.stopReason)
        assertEquals("partial", last.text)
        assertFalse(loop.isRunning)
    }

    @Test
    fun abortDuringAToolRecordsAnAbortedToolResult() = runBlocking {
        val loop = AgentLoop(ScriptedLlm(toolTurn(call("c1", "hang", "{}")), answer("never requested")))
        val recorder = Recorder()
        val job = launch(Dispatchers.Default) { loop.run(listOf(userMessage("hi")), context(listOf(hanging)), recorder::emit) }
        recorder.awaitUntil { events -> events.any { it is AgentEvent.ToolExecutionStart } }

        loop.abort()
        withTimeout(5_000) { job.join() }

        val end = recorder.events.last() as AgentEvent.AgentEnd
        assertEquals(listOf("user", "assistant", "toolResult", "assistant"), end.messages.map { it.role })
        val toolResult = end.messages[2] as AgentMessage.ToolResult
        assertTrue(toolResult.isError)
        assertEquals("Operation aborted", toolResult.text)
        assertEquals(StopReason.ABORTED, (end.messages[3] as AgentMessage.Assistant).stopReason)
        // Exactly one ToolExecutionEnd, delivered by the awaiter after the job was cancelled.
        assertEquals(1, recorder.ofType<AgentEvent.ToolExecutionEnd>().size)
        assertTrue(recorder.names.last() == "AgentEnd")
    }

    @Test
    fun cancellingTheOwnerStillClosesTheTranscript() = runBlocking {
        val loop = AgentLoop(StallingLlm())
        val recorder = Recorder()
        val job = launch(Dispatchers.Default) { loop.run(listOf(userMessage("hi")), context(listOf(echo)), recorder::emit) }
        recorder.awaitUntil { events -> events.any { it is AgentEvent.MessageUpdate } }

        job.cancelAndJoin()

        assertEquals("AgentEnd", recorder.names.last())
        val last = (recorder.events.last() as AgentEvent.AgentEnd).messages.last() as AgentMessage.Assistant
        assertEquals(StopReason.ABORTED, last.stopReason)
        assertEquals("partial", last.text)
        assertFalse(loop.isRunning)
    }

    @Test
    fun transformAndConvertChangeOnlyWhatTheModelSees() = runBlocking {
        val llm = ScriptedLlm(answer("ok"))
        val context = context(listOf(echo), userMessage("old question"))
        val loop = AgentLoop(
            llm,
            AgentLoopConfig(
                transformContext = { messages -> messages.drop(1) },
                convertToLlm = { messages ->
                    messages.map { message ->
                        (message as? AgentMessage.User)?.copy(content = listOf(ContentBlock.Text("redacted"))) ?: message
                    }
                },
            ),
        )

        loop.run(listOf(userMessage("new question")), context, Recorder()::emit)

        assertEquals(listOf("user"), llm.requests[0].messages.map { it.role })
        assertEquals("redacted", (llm.requests[0].messages[0] as AgentMessage.User).text)
        assertEquals(listOf("user", "user", "assistant"), context.messages.map { it.role })
        assertEquals("new question", (context.messages[1] as AgentMessage.User).text)
    }

    @Test
    fun aRunEndsAtItsTurnLimitWithOneLastPlainAnswer() = runBlocking {
        val llm = ScriptedLlm(
            toolTurn(call("c1", "echo", """{"text":"one"}""")),
            toolTurn(call("c2", "echo", """{"text":"two"}""")),
            toolTurn(call("c3", "echo", """{"text":"three"}""")),
            answer("That is as far as I got."),
            answer("never requested"),
        )
        val loop = AgentLoop(llm, AgentLoopConfig(maxTurns = 4))

        val produced = loop.run(listOf(userMessage("hi")), context(listOf(echo)), Recorder()::emit)

        assertEquals(4, llm.requests.size)
        assertTrue(llm.requests[2].tools.isNotEmpty())
        assertEquals("system", llm.requests[2].systemPrompt)
        // The last turn offers no tools and tells the model why.
        assertTrue(llm.requests[3].tools.isEmpty())
        assertTrue(llm.requests[3].systemPrompt.startsWith("system"))
        assertTrue(llm.requests[3].systemPrompt.contains("no tools left"))
        assertEquals("That is as far as I got.", (produced.last() as AgentMessage.Assistant).text)
        assertEquals(
            listOf("user", "assistant", "toolResult", "assistant", "toolResult", "assistant", "toolResult", "assistant"),
            produced.map { it.role },
        )
    }

    @Test
    fun toolsAskedForOnTheLastTurnAreAnsweredNotRunAndTheRunEnds() = runBlocking {
        var ran = 0
        val counting = AgentTool("echo", "Echo", "Returns its text", NO_ARGS) {
            ran += 1
            AgentToolResult.text("ran")
        }
        // A model that ignores the missing tools.
        val llm = ScriptedLlm(toolTurn(call("c1", "echo", "{}")), toolTurn(call("c2", "echo", "{}")), answer("never requested"))
        val loop = AgentLoop(llm, AgentLoopConfig(maxTurns = 2))

        val produced = loop.run(listOf(userMessage("hi")), context(listOf(counting)), Recorder()::emit)

        assertEquals(2, llm.requests.size)
        assertEquals(1, ran)
        val refused = produced.last() as AgentMessage.ToolResult
        assertTrue(refused.isError)
        assertEquals("c2", refused.toolCallId)
        assertEquals(listOf("user", "assistant", "toolResult", "assistant", "toolResult"), produced.map { it.role })
    }

    @Test
    fun withoutALimitTheModelKeepsItsTools() = runBlocking {
        val llm = ScriptedLlm(*(1..30).map { toolTurn(call("c$it", "echo", "{}")) }.toTypedArray(), answer("done"))
        val loop = AgentLoop(llm, AgentLoopConfig(maxTurns = AgentLoopConfig.NO_TURN_LIMIT))

        loop.run(listOf(userMessage("hi")), context(listOf(echo)), Recorder()::emit)

        assertEquals(31, llm.requests.size)
        assertTrue(llm.requests.all { it.tools.isNotEmpty() && it.systemPrompt == "system" })
    }

    private fun context(tools: List<AgentTool>, vararg history: AgentMessage) =
        AgentContext("system", ArrayList(history.toList()), tools)
}

private fun answer(text: String) = AgentMessage.Assistant(content = listOf(ContentBlock.Text(text)))

private fun toolTurn(vararg calls: ContentBlock.ToolCall) =
    AgentMessage.Assistant(content = calls.toList(), stopReason = StopReason.TOOL_USE)

private fun call(id: String, name: String, arguments: String) = ContentBlock.ToolCall(id, name, arguments)

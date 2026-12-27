package com.mobiinfer.demo.agent

import com.mobiinfer.demo.agent.decision.ChatRecovery
import com.mobiinfer.demo.agent.decision.ReplyChoices
import com.mobiinfer.demo.agent.decision.Classifier
import com.mobiinfer.demo.agent.decision.Verdict
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

class AgentRuntimeTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    /** A model whose turns come from a script; the requests are kept for assertions. */
    private class Scripted(private val turn: suspend (Int) -> AgentMessage.Assistant) : AgentLlmClient {
        val requests = ArrayList<AgentLlmRequest>()
        override suspend fun stream(
            request: AgentLlmRequest,
            onDelta: suspend (AssistantDelta, AgentMessage.Assistant) -> Unit,
        ): AgentMessage.Assistant {
            requests += request
            return turn(requests.size)
        }
    }

    private val echo = AgentTool("echo", "Echo", "Returns its text", TEXT_ARG) { AgentToolResult.text(args.string("text")) }

    private val gate = CompletableDeferred<Unit>()

    /** Waits for [gate] before answering; used to hold a run open. */
    private val slow = AgentTool("slow", "Slow", "Waits for a gate", NO_ARGS) {
        gate.await()
        AgentToolResult.text("finally")
    }

    private lateinit var scope: CoroutineScope

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun runtime(llm: AgentLlmClient, contextWindow: () -> Int? = { null }): AgentRuntime {
        scope = CoroutineScope(Job() + Dispatchers.Default)
        return AgentRuntime(llm, scope, { listOf(echo, slow) }, { "be brief" }, contextWindow)
    }

    /** The model's first turn: some text and a call of `echo`. */
    private fun looking() = AgentMessage.Assistant(
        listOf(ContentBlock.Text("Looking."), ContentBlock.ToolCall("c1", "echo", """{"text":"hi"}""")),
        stopReason = StopReason.TOOL_USE,
    )

    private fun answer(text: String) = AgentMessage.Assistant(listOf(ContentBlock.Text(text)))

    private fun summary(text: String) = AgentMessage.Assistant(listOf(ContentBlock.Text(text)))

    private val overflow = AgentMessage.Assistant(
        stopReason = StopReason.ERROR,
        errorMessage = "HTTP 400: the request exceeds the available context size, try increasing it",
    )

    /** Earlier turns, about 10,000 tokens by the app's estimate. */
    private fun oldTurns(): List<AgentMessage> = (1..6).flatMap { round ->
        listOf(userMessage("old question $round ${"q".repeat(3000)}"), answer("old answer $round ${"a".repeat(3000)}"))
    }

    private fun AgentRuntime.finished(): RunSnapshot = runBlocking {
        withTimeout(5_000) { snapshot.first { it?.finished == true } }!!
    }

    private fun AgentRuntime.awaitItem(predicate: (RunItem) -> Boolean): RunSnapshot = runBlocking {
        withTimeout(5_000) { snapshot.first { snap -> snap?.items?.any(predicate) == true } }!!
    }

    private fun awaitUntil(condition: () -> Boolean) = runBlocking {
        withTimeout(5_000) { while (!condition()) delay(10) }
    }

    @Test
    fun aRunShowsItsPromptsTurnsAndToolCallsInOrderAndKeepsATranscript() {
        val file = File(tempFolder.root, "conv-1/agent.jsonl")
        val llm = Scripted({ index -> if (index == 1) looking() else answer("Done.") })
        val runtime = runtime(llm)

        assertTrue(runtime.start(listOf(userMessage("earlier")), userMessage("start this"), "conv-1", AgentTranscript(file)))

        val snapshot = runtime.finished()
        assertEquals("conv-1", snapshot.sessionId)
        assertNull(snapshot.failure)
        val keys = snapshot.items.map { it.key }
        assertEquals(keys.distinct(), keys)
        assertEquals(listOf("Prompt", "Reply", "ToolCall", "Reply"), snapshot.items.map { it::class.simpleName })
        val prompt = snapshot.items[0] as RunItem.Prompt
        assertEquals("start this", prompt.message.text)
        assertFalse(prompt.queued)
        val reply = snapshot.items[1] as RunItem.Reply
        assertEquals("Looking.", reply.message.text)
        assertFalse(reply.streaming)
        val call = snapshot.items[2] as RunItem.ToolCall
        assertEquals("c1", call.callId)
        assertEquals(ToolCallState.FINISHED, call.state)
        assertEquals("hi", call.result)
        assertFalse(call.isError)
        assertEquals("Done.", (snapshot.items[3] as RunItem.Reply).message.text)
        assertFalse(runtime.isRunning)

        // What the model saw: the earlier turns, then the prompt, then the tool result.
        assertEquals("be brief", llm.requests[0].systemPrompt)
        assertEquals(listOf("earlier", "start this"), llm.requests[0].messages.map { (it as AgentMessage.User).text })
        assertEquals("hi", (llm.requests[1].messages.last() as AgentMessage.ToolResult).text)

        // Every finished message of the run is in Pi's session format.
        val lines = file.readLines()
        assertTrue(lines[0], lines[0].startsWith("""{"type":"session","version":1,"id":"conv-1","""))
        assertEquals(listOf("user", "assistant", "toolResult", "assistant"), AgentTranscript(file).toMessages().map { it.role })
    }

    @Test
    fun steeringIsShownAtOnceAndTakenAfterTheTurn() {
        val release = CompletableDeferred<Unit>()
        val llm = Scripted({ index -> if (index == 1) release.await().let { looking() } else answer("Done.") })
        val runtime = runtime(llm)
        runtime.start(emptyList(), userMessage("first"))
        awaitUntil { llm.requests.size == 1 }

        assertTrue(runtime.steer(" and this "))
        val queued = runtime.snapshot.value!!.items.last() as RunItem.Prompt
        assertEquals("and this", queued.message.text)
        assertTrue(queued.queued)
        release.complete(Unit)

        val snapshot = runtime.finished()
        val prompts = snapshot.items.filterIsInstance<RunItem.Prompt>()
        assertEquals(listOf("first", "and this"), prompts.map { it.message.text })
        assertFalse(prompts.any { it.queued })
        // The model was told after the first turn's tool result, not before its first turn.
        assertEquals(listOf("user", "assistant", "toolResult", "user"), llm.requests[1].messages.map { it.role })
    }

    @Test
    fun anAbortKeepsWhatWasProducedAndClosesTheRun() {
        val llm = Scripted({ index ->
            if (index == 1) {
                AgentMessage.Assistant(
                    listOf(ContentBlock.Text("Half an answer."), ContentBlock.ToolCall("s1", "slow", "{}")),
                    stopReason = StopReason.TOOL_USE,
                )
            } else {
                answer("never seen")
            }
        })
        val runtime = runtime(llm)
        runtime.start(emptyList(), userMessage("go"))

        runtime.awaitItem { it is RunItem.ToolCall }
        runtime.abort()

        val snapshot = runtime.finished()
        runBlocking {
            withTimeout(5_000) { while (runtime.recentEvents().lastOrNull() !is AppEvent.RunFinished) delay(5) }
        }
        assertEquals(AppEvent.Outcome.CANCELLED, (runtime.recentEvents().last() as AppEvent.RunFinished).outcome)
        assertTrue(snapshot.finished)
        val call = snapshot.items.first { it is RunItem.ToolCall } as RunItem.ToolCall
        assertEquals(ToolCallState.FINISHED, call.state)
        assertTrue(call.isError)
        assertEquals("Operation aborted", call.result)
        val replies = snapshot.items.filterIsInstance<RunItem.Reply>()
        assertEquals(2, replies.size)
        assertEquals("Half an answer.", replies[0].message.text)
        assertEquals(StopReason.ABORTED, replies.last().message.stopReason)
        assertFalse(replies.last().streaming)
        // No further request went out after the stop.
        assertEquals(1, llm.requests.size)
        assertFalse(runtime.isRunning)
    }

    @Test
    fun onlyOneRunAtATimeAndANewOneStartsClean() {
        val release = CompletableDeferred<Unit>()
        val llm = Scripted({ _ -> release.await(); answer("ok") })
        val runtime = runtime(llm)

        assertTrue(runtime.start(emptyList(), userMessage("one")))
        awaitUntil { llm.requests.size == 1 }
        assertFalse(runtime.start(emptyList(), userMessage("two")))
        assertFalse(runtime.steer("   "))
        release.complete(Unit)
        assertEquals("one", (runtime.finished().items[0] as RunItem.Prompt).message.text)

        assertTrue(runtime.start(emptyList(), userMessage("three")))
        val again = runtime.finished()
        assertEquals(listOf("three"), again.items.filterIsInstance<RunItem.Prompt>().map { it.message.text })
    }

    @Test
    fun aCrashInsideTheRunIsReportedInsteadOfThrown() {
        val runtime = runtime(Scripted({ _ -> throw IllegalStateException("engine gone") }))

        runtime.start(emptyList(), userMessage("hello"))

        val snapshot = runtime.finished()
        assertEquals("engine gone", snapshot.failure)
        assertTrue(snapshot.finished)
        assertFalse(runtime.isRunning)
    }

    @Test
    fun steeringNeedsARunningAgent() {
        val runtime = runtime(Scripted({ _ -> answer("x") }))

        assertFalse(runtime.steer("nobody home"))
        // Stopping with nothing going is harmless.
        runtime.abort()
        assertNull(runtime.snapshot.value)
    }

    @Test
    fun aFinishedRunIsSavedByNobodyUntilAScreenTakesIt() {
        val llm = Scripted({ _ -> answer("Done.") })
        val runtime = runtime(llm)
        assertTrue("Nothing has run, so nothing is waiting", runtime.resultTaken)

        runtime.start(emptyList(), userMessage("first"), "conv-1")
        val first = runtime.finished()
        assertFalse("Ended with no screen drawing it", runtime.resultTaken)

        runtime.markResultTaken(first)
        assertTrue(runtime.resultTaken)

        // A screen reporting a run that a newer one replaced changes nothing.
        runtime.start(emptyList(), userMessage("second"), "conv-1")
        val second = runtime.finished()
        assertFalse(runtime.resultTaken)
        runtime.markResultTaken(first)
        assertFalse(runtime.resultTaken)
        runtime.markResultTaken(second)
        assertTrue(runtime.resultTaken)
    }

    @Test
    fun beforeATurnThatWouldNotFitTheOlderTurnsAreSummarised() {
        val llm = Scripted({ index ->
            when (index) {
                1 -> looking()
                2 -> summary("## Earlier\nThe user wanted a report.")
                else -> answer("Done.")
            }
        })
        val runtime = runtime(llm, contextWindow = { 1000 })

        runtime.start(oldTurns(), userMessage("start this"))

        val snapshot = runtime.finished()
        assertNull(snapshot.failure)
        assertEquals(3, llm.requests.size)
        // The first turn saw everything; the second saw the summary and only the recent part.
        assertTrue(llm.requests[0].messages.size > 12)
        assertTrue(llm.requests[1].systemPrompt.startsWith("You summarise the older part"))
        assertTrue(llm.requests[1].tools.isEmpty())
        val second = llm.requests[2].messages
        assertTrue((second[0] as AgentMessage.User).text.startsWith("<summary>\n## Earlier"))
        assertTrue(second.size < 12)
        assertEquals("hi", (second.last() as AgentMessage.ToolResult).text)
        // The model's next reply says what happened; the screen keeps every turn.
        val last = snapshot.items.last() as RunItem.Reply
        assertEquals("Done.", last.message.text)
        assertEquals(Compactor.SUMMARISED_NOTE, last.status)
        assertEquals(4, snapshot.items.size)
    }

    @Test
    fun aRequestThatDidNotFitIsCompactedOnceAndTheRunGoesOn() {
        val file = File(tempFolder.root, "conv-1/agent.jsonl")
        val llm = Scripted({ index ->
            when (index) {
                1 -> looking().copy(usage = TokenUsage(input = 10))
                2 -> overflow
                3 -> summary("## Earlier\nA report was asked for.")
                else -> answer("Picked up again.")
            }
        })
        val runtime = runtime(llm, contextWindow = { 16384 })

        runtime.start(oldTurns(), userMessage("start this"), "conv-1", AgentTranscript(file))

        val snapshot = runtime.finished()
        assertNull(snapshot.failure)
        assertEquals(4, llm.requests.size)
        assertTrue(llm.requests[2].systemPrompt.startsWith("You summarise the older part"))
        val resumed = llm.requests[3]
        assertTrue((resumed.messages[0] as AgentMessage.User).text.startsWith("<summary>"))
        assertTrue((resumed.messages.last() as AgentMessage.User).text.startsWith("[The conversation's context was compacted"))
        assertTrue(resumed.tools.isNotEmpty())
        // On screen the failed turn is only a note, and the runtime's own prompt is not a bubble.
        assertEquals(listOf("Prompt", "Reply", "ToolCall", "Reply", "Reply"), snapshot.items.map { it::class.simpleName })
        val note = snapshot.items[3] as RunItem.Reply
        assertEquals(StopReason.STOP, note.message.stopReason)
        assertEquals(Compactor.SUMMARISED_NOTE, note.status)
        assertEquals("Picked up again.", (snapshot.items.last() as RunItem.Reply).message.text)
        // The record keeps everything, the runtime's prompt included.
        val recorded = AgentTranscript(file).toMessages()
        assertEquals(listOf("user", "assistant", "toolResult", "assistant", "user", "assistant"), recorded.map { it.role })
        assertTrue((recorded[4] as AgentMessage.User).text.startsWith("[The conversation's context was compacted"))
    }

    @Test
    fun aSecondOverflowAfterCompactionEndsTheRunWithItsError() {
        val llm = Scripted({ index ->
            when (index) {
                1 -> looking().copy(usage = TokenUsage(input = 10))
                3 -> summary("summary")
                else -> overflow
            }
        })
        val runtime = runtime(llm, contextWindow = { 16384 })

        runtime.start(oldTurns(), userMessage("start this"))

        val snapshot = runtime.finished()
        assertEquals(4, llm.requests.size)
        val last = snapshot.items.last() as RunItem.Reply
        assertEquals(StopReason.ERROR, last.message.stopReason)
        assertEquals(overflow.errorMessage, last.message.errorMessage)
        assertNull(last.status)
    }

    @Test
    fun stoppingTheRunAlsoStopsASummaryBeingWritten() {
        val writing = CompletableDeferred<Unit>()
        val llm = Scripted({ index ->
            when (index) {
                1 -> looking().copy(usage = TokenUsage(input = 10))
                2 -> overflow
                3 -> {
                    writing.complete(Unit)
                    awaitCancellation()
                }
                else -> answer("never reached")
            }
        })
        val runtime = runtime(llm, contextWindow = { 16384 })
        runtime.start(oldTurns(), userMessage("start this"))
        runBlocking { withTimeout(5_000) { writing.await() } }

        runtime.abort()
        val snapshot = runtime.finished()

        assertEquals(3, llm.requests.size)
        assertFalse(runtime.isRunning)
        assertNull(snapshot.failure)
        assertEquals(StopReason.ERROR, (snapshot.items.last() as RunItem.Reply).message.stopReason)
    }

    @Test
    fun aRequestedCompactionHappensFirstThoughTheContextWouldFit() {
        val llm = Scripted({ index -> if (index == 1) summary("## Earlier\nA report was wanted.") else answer("Done.") })
        val runtime = runtime(llm, contextWindow = { 16384 })
        runtime.requestCompaction()

        runtime.start(oldTurns(), userMessage("start this"))

        val snapshot = runtime.finished()
        assertEquals(2, llm.requests.size)
        assertTrue(llm.requests[0].systemPrompt.startsWith("You summarise the older part"))
        assertTrue((llm.requests[1].messages[0] as AgentMessage.User).text.startsWith("<summary>"))
        assertEquals(Compactor.SUMMARISED_NOTE, (snapshot.items.last() as RunItem.Reply).status)
        // Asked for once: it is not done again for the same run.
        assertEquals(2, llm.requests.size)
    }

    @Test
    fun aRequestThatFindsNothingOldEnoughSaysSo() {
        val llm = Scripted({ _ -> answer("Done.") })
        val runtime = runtime(llm, contextWindow = { 16384 })
        runtime.requestCompaction()

        runtime.start(emptyList(), userMessage("start this"))

        val snapshot = runtime.finished()
        assertEquals(1, llm.requests.size)
        assertEquals(Compactor.NOTHING_NOTE, (snapshot.items.last() as RunItem.Reply).status)
    }

    @Test
    fun aRequestMadeWhileTheAgentWorksIsTakenAtItsNextTurn() {
        val release = CompletableDeferred<Unit>()
        val llm = Scripted({ index ->
            when (index) {
                1 -> release.await().let { looking() }
                2 -> summary("## Earlier\nOld work.")
                else -> answer("Done.")
            }
        })
        val runtime = runtime(llm, contextWindow = { 16384 })
        runtime.start(oldTurns(), userMessage("start this"))
        awaitUntil { llm.requests.size == 1 }

        runtime.requestCompaction()
        release.complete(Unit)
        val snapshot = runtime.finished()

        assertEquals(listOf(3), listOf(llm.requests.size))
        assertTrue(llm.requests[1].systemPrompt.startsWith("You summarise the older part"))
        assertTrue((llm.requests[2].messages[0] as AgentMessage.User).text.startsWith("<summary>"))
        assertEquals(Compactor.SUMMARISED_NOTE, (snapshot.items.last() as RunItem.Reply).status)
    }

    @Test
    fun theToolsOnOfferAreNamedWithWhatTheyAreFor() {
        val described = runtime(Scripted({ _ -> answer("x") })).describeTools()

        assertEquals(listOf("echo" to "Returns its text", "slow" to "Waits for a gate"), described)
    }

    @Test
    fun toolsThatChangedWhileTheRunWasGoingAreOfferedOnTheNextTurn() {
        // As after a plugin the agent itself wrote in its first turn.
        var generation = 0
        var served = -1
        var prompts = 0
        val late = AgentTool("late", "Late", "Arrived meanwhile", NO_ARGS) { AgentToolResult.text("here") }
        val add = AgentTool("add", "Add", "Brings a new tool", NO_ARGS) {
            generation++
            AgentToolResult.text("added")
        }
        val llm = Scripted { turn ->
            if (turn == 1) AgentMessage.Assistant(listOf(ContentBlock.ToolCall("c1", "add", "{}")), stopReason = StopReason.TOOL_USE) else answer("done")
        }
        scope = CoroutineScope(Job() + Dispatchers.Default)
        val runtime = AgentRuntime(
            llm,
            scope,
            tools = {
                served = generation
                if (served > 0) listOf(add, late) else listOf(add)
            },
            systemPrompt = { prompts++; "prompt $prompts" },
            contextWindow = { null },
            toolsChanged = { generation != served },
        )

        assertTrue(runtime.start(emptyList(), userMessage("go")))
        runtime.finished()

        // The first request had what there was; the second, made after the change, has the new tool and a prompt to match.
        assertEquals(listOf("add"), llm.requests[0].tools.map { it.name })
        assertEquals(listOf("add", "late"), llm.requests[1].tools.map { it.name })
        assertEquals("prompt 1", llm.requests[0].systemPrompt)
        assertEquals("prompt 2", llm.requests[1].systemPrompt)
    }

    @Test
    fun withNothingChangedThePromptIsNotBuiltAgainBetweenTurns() {
        var prompts = 0
        val llm = Scripted { turn -> if (turn == 1) looking() else answer("done") }
        scope = CoroutineScope(Job() + Dispatchers.Default)
        val runtime = AgentRuntime(llm, scope, { listOf(echo) }, { prompts++; "prompt $prompts" }, { null })

        runtime.start(emptyList(), userMessage("go"))
        runtime.finished()

        assertEquals(2, llm.requests.size)
        assertEquals(1, prompts)
    }

    // ---- what a run tells about itself --------------------------------------------------

    /**
     * What [AgentRuntime.events] carried while [run] went, from before it
     * began until the run's ending has come through.
     */
    private fun AgentRuntime.eventsOf(run: suspend () -> Unit): List<AppEvent> = runBlocking {
        val seen = CopyOnWriteArrayList<AppEvent>()
        val collecting = launch(Dispatchers.Unconfined) { events.collect { seen += it } }
        try {
            run()
            // The ending comes a moment after the snapshot closes: the ring has it then, not before.
            withTimeout(5_000) { while (seen.lastOrNull() !is AppEvent.RunFinished) delay(5) }
            seen.toList()
        } finally {
            collecting.cancel()
        }
    }

    /** The model's first turn: a note in passing and a call of [tool]. */
    private fun lookingAt(tool: String, arguments: String = "{}") = AgentMessage.Assistant(
        listOf(ContentBlock.Text("Looking."), ContentBlock.ToolCall("c1", tool, arguments)),
        stopReason = StopReason.TOOL_USE,
    )

    @Test
    fun aRunTellsWhatItDidAsEventsInOrder() {
        val llm = Scripted({ index -> if (index == 1) looking() else answer("Done.") })
        val runtime = runtime(llm)
        val events = runtime.eventsOf { runtime.start(listOf(userMessage("earlier")), userMessage("start this"), "conv-1") }

        // Tokens are not events: a run that begins, takes its prompt, calls a tool, answers and ends is six.
        assertEquals(listOf("run_started", "prompt", "tool_called", "tool_finished", "reply", "run_finished"), events.map { it.kind })
        assertEquals(listOf("conv-1"), events.map { it.conversation }.distinct())
        assertEquals("", (events[0] as AppEvent.RunStarted).text)
        assertEquals("start this", (events[1] as AppEvent.PromptReceived).text)
        val called = events[2] as AppEvent.ToolCalled
        assertEquals("echo", called.tool)
        assertEquals("""{"text":"hi"}""", called.text)
        val finished = events[3] as AppEvent.ToolFinished
        assertEquals("echo", finished.tool)
        assertTrue(finished.ok)
        assertEquals("hi", finished.text)
        assertEquals("Done.", (events[4] as AppEvent.ReplyFinished).text)
        // Text beside a tool call is a note in passing, not a reply the user is shown.
        assertEquals(1, events.count { it is AppEvent.ReplyFinished })
        assertEquals("", (events[5] as AppEvent.RunFinished).text)
        assertTrue(events.none { it.byDecision })
        assertEquals(1, events.map { requireNotNull(it.trace).runId }.distinct().size)
        assertEquals(listOf(0, 1, 1, 1, 2, 2), events.map { it.trace?.turn })
        assertEquals(called.trace?.callId, finished.trace?.callId)
        assertTrue(requireNotNull(finished.durationMs) >= 0)
        assertEquals(AppEvent.Outcome.COMPLETED, (events.last() as AppEvent.RunFinished).outcome)
        // The same ones are kept for a rule being written against them.
        assertEquals(events, runtime.recentEvents())
    }

    @Test
    fun aFailedToolIsAnEventThatSaysSoAndAFailedRunSaysWhy() {
        val boom = AgentTool("boom", "Boom", "Fails", NO_ARGS) { throw IllegalStateException("no way") }
        scope = CoroutineScope(Job() + Dispatchers.Default)
        val runtime = AgentRuntime(Scripted({ index -> if (index == 1) lookingAt("boom") else answer("Done.") }), scope, { listOf(boom) }, { "be brief" })
        val events = runtime.eventsOf { runtime.start(emptyList(), userMessage("go"), "conv-2") }

        val finished = events.first { it is AppEvent.ToolFinished } as AppEvent.ToolFinished
        assertFalse(finished.ok)
        assertTrue(finished.text, finished.text.startsWith("[failed] ") && finished.text.contains("no way"))

        // A run that fails as a whole ends with why.
        val broken = Scripted { _ -> throw IllegalStateException("boom in the engine") }
        scope = CoroutineScope(Job() + Dispatchers.Default)
        val other = AgentRuntime(broken, scope, { listOf(echo) }, { "be brief" })
        val ended = other.eventsOf { other.start(emptyList(), userMessage("go"), "conv-3") }
        assertEquals(listOf("run_started", "prompt", "run_finished"), ended.map { it.kind })
        assertEquals("boom in the engine", (ended.last() as AppEvent.RunFinished).text)
        assertEquals(AppEvent.Outcome.FAILED, (ended.last() as AppEvent.RunFinished).outcome)
    }

    @Test
    fun onlyTheCompletedUserRunOffersChoicesAndItsPublicEventStaysBounded() {
        val ending = "Would you prefer tea or coffee?"
        val longReply = "Background. ".repeat(300) + ending
        val llm = Scripted { index -> if (index == 1) looking() else answer(longReply) }
        scope = CoroutineScope(Job() + Dispatchers.Default)
        val runtime = AgentRuntime(llm, scope, { listOf(echo) }, { "be brief" })
        val judged = CopyOnWriteArrayList<String>()
        val choices = ReplyChoices(scope, Classifier { _, events ->
            judged.add(events.single().text)
            Verdict.Decided("choice", 0.97, "")
        }, { true })
        runtime.replyChoices = choices
        val events = runtime.eventsOf { runtime.start(emptyList(), userMessage("go"), "chat") }
        val offer = runBlocking { withTimeout(5_000) { choices.offer.first { it != null }!! } }
        assertEquals(listOf("tea", "coffee"), offer.options)
        assertEquals(AppEvent.cut(longReply), events.filterIsInstance<AppEvent.ReplyFinished>().single().text)
        runtime.eventsOf { runtime.start(emptyList(), userMessage("follow up"), "chat", byDecision = true) }
        assertNull(choices.offer.value)
        assertEquals(listOf("$ending\nIs the user being offered a choice?"), judged)
        assertEquals(3, llm.requests.size)
    }

    @Test
    fun recoveryFollowsTheFailedCallWithoutStartingAnotherTurn() {
        val fetch = AgentTool("fetch_url", "Fetch", "Fetch a page", NO_ARGS) {
            throw java.net.SocketTimeoutException("Timeout")
        }
        val llm = Scripted { index ->
            if (index > 2) answer("I could not reach that page.") else AgentMessage.Assistant(
                listOf(ContentBlock.ToolCall("fetch-$index", "fetch_url", """{"url":"https://example.org"}""")),
                stopReason = StopReason.TOOL_USE,
            )
        }
        scope = CoroutineScope(Job() + Dispatchers.Default)
        val runtime = AgentRuntime(llm, scope, { listOf(fetch) }, { "be brief" })
        val recovery = ChatRecovery(scope, Classifier { _, _ ->
            assertFalse(runtime.isRunning)
            Verdict.Decided("change_approach", 0.95, "The source text is missing.")
        }, { true }, { false })
        runtime.recovery = recovery
        val events = runtime.eventsOf { runtime.start(emptyList(), userMessage("Summarize this page"), "chat") }
        val suggestion = runBlocking { withTimeout(5_000) { recovery.suggestion.first { it != null }!! } }
        assertEquals(events.first().trace?.runId, suggestion.runId)
        assertEquals("fetch-2", suggestion.callId)
        assertTrue(recovery.consume(suggestion))
        assertEquals(3, llm.requests.size)
        assertEquals(1, events.count { it is AppEvent.PromptReceived })
    }

    @Test
    fun failedToolEventsKeepTypedCauseAcrossRetriesAndRuns() {
        val boom = AgentTool("boom", "Boom", "Fails", NO_ARGS) { throw java.net.SocketTimeoutException("slow") }
        val llm = Scripted { index -> if (index == 4 || index >= 6) answer("done") else lookingAt("boom") }
        scope = CoroutineScope(Job() + Dispatchers.Default)
        val runtime = AgentRuntime(llm, scope, { listOf(boom) }, { "be brief" })
        val first = runtime.eventsOf { runtime.start(emptyList(), userMessage("go"), "chat") }
        val second = runtime.eventsOf { runtime.start(emptyList(), userMessage("again"), "chat") }
        val attempts = (first + second).filterIsInstance<AppEvent.ToolFinished>()
        assertEquals(listOf(1, 2, 3, 1), attempts.map { it.consecutiveFailures })
        assertTrue(attempts.all { it.failure == AppEvent.Failure.TIMEOUT })
        assertFalse(first.first().trace?.runId == second.first().trace?.runId)
    }

    @Test
    fun aRunARuleStartedIsMarkedSoInItsEvents() {
        val runtime = runtime(Scripted({ answer("done") }))
        val events = runtime.eventsOf { runtime.start(emptyList(), userMessage("go"), "conv-4", byDecision = true) }

        assertEquals(listOf("run_started", "prompt", "reply", "run_finished"), events.map { it.kind })
        assertTrue(events.all { it.byDecision })
    }

    @Test
    fun textARuleSteersWithMarksTheRunFromThere() {
        val release = CompletableDeferred<Unit>()
        val llm = Scripted({ index -> if (index == 1) release.await().let { looking() } else answer("Done.") })
        val runtime = runtime(llm)
        val events = runtime.eventsOf {
            runtime.start(emptyList(), userMessage("first"), "conv-5")
            withTimeout(5_000) { while (llm.requests.isEmpty()) delay(5) }
            assertTrue(runtime.steer("go on", byDecision = true))
            release.complete(Unit)
        }

        assertEquals(listOf("run_started", "prompt", "tool_called", "tool_finished", "prompt", "reply", "run_finished"), events.map { it.kind })
        // What came before the steer is the user's own; from the steer on, the rule's.
        assertFalse(events[0].byDecision)
        assertFalse(events[1].byDecision)
        assertTrue(events.drop(2).all { it.byDecision })
        assertEquals("go on", (events[4] as AppEvent.PromptReceived).text)
    }

    @Test
    fun theLastEventsAreKeptForEachConversationOnly() {
        val runtime = runtime(Scripted({ answer("done") }))
        runtime.eventsOf { runtime.start(emptyList(), userMessage("first"), "one") }
        runtime.eventsOf { runtime.start(emptyList(), userMessage("second"), "two") }

        val prompts = runtime.recentEvents(20).filterIsInstance<AppEvent.PromptReceived>()
        assertEquals(listOf("first", "second"), prompts.map { it.text })
        assertEquals(listOf("second"), runtime.recentEvents(20, "two").filterIsInstance<AppEvent.PromptReceived>().map { it.text })
        assertEquals(listOf("first"), runtime.recentEvents(20, "one").filterIsInstance<AppEvent.PromptReceived>().map { it.text })
        assertEquals(2, runtime.recentEvents(2).size)
        assertTrue(runtime.recentEvents(10, "nowhere").isEmpty())
    }

    private companion object {
        const val TEXT_ARG = """{"type":"object","required":["text"],"properties":{"text":{"type":"string"}}}"""
        const val NO_ARGS = """{"type":"object"}"""
    }
}

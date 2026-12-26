package com.mobiinfer.demo.agent.decision

import com.mobiinfer.demo.agent.AgentEvent
import com.mobiinfer.demo.agent.AgentToolResult
import com.mobiinfer.demo.agent.AppEvent
import com.mobiinfer.demo.agent.RunEvents
import com.mobiinfer.demo.agent.userMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class ChatRecoveryTest {
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private var enabled = true
    private var concurrent = true
    private val inputs = mutableListOf<String>()
    private var reply: suspend () -> Verdict = { Verdict.Decided("change_approach", 0.91, "unused") }
    private val recovery = ChatRecovery(
        scope,
        Classifier { rule, events ->
            assertEquals(DecisionStore.LOCAL, rule.classifier)
            assertTrue(rule.actions.isEmpty())
            inputs += ClassifierPrompt.event(events)
            reply()
        },
        { enabled }, { concurrent },
    )
    private val events = RunEvents("chat")
    private var callId = 0

    @After fun close() = scope.cancel()

    private fun emit(step: AgentEvent, byDecision: Boolean = false) {
        events.step(step, byDecision)?.let(recovery::observe)
    }

    private fun start(byDecision: Boolean = false) {
        recovery.observe(events.started(byDecision))
        emit(AgentEvent.TurnStart)
        emit(AgentEvent.MessageEnd(userMessage("Summarize https://private.test/article")), byDecision)
    }

    private fun attempt(
        target: String = "secret",
        failure: AppEvent.Failure? = AppEvent.Failure.TIMEOUT,
        tool: String = "fetch_url",
        byDecision: Boolean = false,
    ) {
        val id = "call-${++callId}"
        emit(AgentEvent.ToolExecutionStart(id, tool, """{"url":"$target"}"""), byDecision)
        val result = failure?.let { AgentToolResult.error("sensitive message", it) } ?: AgentToolResult.text("ok")
        emit(AgentEvent.ToolExecutionEnd(id, tool, result, failure != null), byDecision)
    }

    @Test fun sameTargetAcrossTurnsOnlyAndInputIsBounded() {
        start()
        attempt("a")
        attempt("b")
        attempt("b", AppEvent.Failure.NETWORK)
        attempt("b", null)
        attempt()
        assertTrue(inputs.isEmpty())
        emit(AgentEvent.TurnStart)
        attempt()
        val hint = requireNotNull(recovery.suggestion.value)
        assertEquals("chat", hint.conversation)
        assertEquals("call-6", hint.callId)
        assertEquals(2, hint.attempts)
        assertEquals(ChatRecovery.Action.PASTE_TEXT, hint.action)
        val input = inputs.single()
        assertTrue(input.contains("Summarize"))
        // Error details select the rule locally. The model only classifies the request.
        assertFalse(input.contains("timeout"))
        assertFalse(input.contains("fetch_url"))
        assertEquals(AppEvent.Failure.TIMEOUT, hint.failure)
        for (excluded in listOf("secret", "private.test", "sensitive message", "call-6", hint.runId)) {
            assertFalse(input, input.contains(excluded))
        }
        attempt()
        assertTrue(recovery.consume(hint))
        assertFalse(recovery.consume(hint))
        attempt()
        recovery.observe(events.finished(null, false, false))
        assertNull(recovery.suggestion.value)
        assertEquals(1, inputs.size)
    }

    @Test fun sharedModelWaitsAndSuccessfulRetryCancelsWork() {
        concurrent = false
        start()
        repeat(2) { attempt() }
        assertTrue(inputs.isEmpty())
        attempt(failure = null)
        recovery.observe(events.finished(null, false, false))
        assertTrue(inputs.isEmpty())
        start()
        repeat(2) { attempt() }
        assertTrue(inputs.isEmpty())
        recovery.observe(events.finished(null, false, false))
        assertEquals(1, inputs.size)
        assertNotNull(recovery.suggestion.value)
    }

    @Test fun disabledRefusedAbortedOrRuleInitiatedStepsStayQuiet() {
        enabled = false
        start()
        repeat(2) { attempt() }
        enabled = true
        start(true)
        repeat(2) { attempt(byDecision = true) }
        start()
        for (failure in listOf(AppEvent.Failure.ABORTED, AppEvent.Failure.REFUSED, AppEvent.Failure.INVALID)) {
            repeat(2) { attempt(failure = failure) }
        }
        assertTrue(inputs.isEmpty())
    }

    @Test fun cannotReviveAfterSuccessCancellationQuestionOrReplacement() = runBlocking {
        for (change in listOf("success", "cancel", "prompt", "question", "other run", "disable")) {
            val wait = CompletableDeferred<Unit>()
            reply = {
                withContext(NonCancellable) { wait.await() }
                Verdict.Decided("change_approach", 1.0, "late")
            }
            start()
            repeat(2) { attempt() }
            when (change) {
                "success" -> attempt(failure = null)
                "cancel" -> recovery.observe(events.finished(null, true, false))
                "prompt" -> emit(AgentEvent.MessageEnd(userMessage("Another task")))
                "question" -> emit(AgentEvent.ToolExecutionStart("q", "ask_user", "{}"))
                "other run" -> recovery.observe(RunEvents("elsewhere").started(false))
                "disable" -> enabled = false
            }
            wait.complete(Unit)
            assertNull(change, recovery.suggestion.value)
        }
        assertEquals(6, inputs.size)
    }

    @Test fun onlyKnownConfidentLabelsCanSuggest() {
        for (verdict in listOf(Verdict.None("busy"), Verdict.Decided("change_approach", 0.79, ""),
            Verdict.Decided("find_information", 0.79, ""),
            Verdict.Decided("none", 1.0, ""), Verdict.Decided("send", 1.0, ""))) {
            start()
            reply = { verdict }
            repeat(2) { attempt() }
            assertNull(recovery.suggestion.value)
        }
        start()
        reply = { Verdict.Decided("change_approach", 0.95, "") }
        repeat(2) { attempt(tool = "read_file") }
        assertEquals(ChatRecovery.Action.CHANGE_APPROACH, recovery.suggestion.value?.action)
        attempt(tool = "read_file", failure = null)
        assertNull(recovery.suggestion.value)
    }

    @Test fun informationRequestsUseTheFailedToolToSelectTheSuggestion() {
        reply = { Verdict.Decided("find_information", 0.95, "") }
        start()
        repeat(2) { attempt(tool = "web_search") }
        assertEquals(ChatRecovery.Action.CHANGE_APPROACH, recovery.suggestion.value?.action)
        start()
        repeat(2) { attempt() }
        assertEquals(ChatRecovery.Action.PASTE_TEXT, recovery.suggestion.value?.action)
    }
}

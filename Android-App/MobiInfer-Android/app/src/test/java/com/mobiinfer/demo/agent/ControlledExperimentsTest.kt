package com.mobiinfer.demo.agent

import com.mobiinfer.demo.LocalServerChatClient.ChatCompletionRequest
import com.mobiinfer.demo.LocalServerChatClient.ServerUsage
import com.mobiinfer.demo.LocalServerChatClient.StreamEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ControlledExperimentsTest {
    private val live = AgentArgs(mapOf("mode" to "live"))

    private class Fixture(route: String = "phone", timeout: Long = 5000) {
        val requests = mutableListOf<ChatCompletionRequest>()
        val trace = RuntimeTrace().apply { begin("a") }
        var approved = true
        var approvals = 0
        var valid = true
        var owner = "a"
        var missing = false
        var drift = false
        var during: suspend (Int) -> Unit = {}
        val offered = RuntimeInspector.definitions { _, _ -> error("never execute tools") } +
            ControlledExperiments.definition { error("never recurse") }
        val original = JsonSchema.toolDefinitionsJson(offered)
        val experiments = ControlledExperiments(
            owner = { owner }, tools = { offered },
            target = {
                ControlledExperiments.Target(route, "test", ChatCompletionSource { request ->
                    flow {
                        requests += request
                        val n = requests.size
                        during(n)
                        emit(StreamEvent.ToolCallDelta(0, name = "run_experiment", argumentsDelta = "private"))
                        emit(StreamEvent.ContentDelta("private"))
                        val tokens = if (n == 2) 190 else if (drift && n == 3) 201 else 200
                        emit(StreamEvent.Completed("stop", usage = if (missing) null else ServerUsage(tokens, 3, tokens + 3, 15)))
                    }
                }) { valid }
            },
            confirm = { _, _ -> approvals++; approved },
            trace = trace, timeoutMs = timeout,
        )

        fun phases() = (trace.read("a", limit = 96)["events"] as List<*>)
            .mapNotNull { (it as Map<*, *>)["phase"] }
    }

    @Test fun bothRoutesUseOnlySyntheticRequestsAndRestoreExactSchemas() = runBlocking {
        for (route in listOf("online", "phone")) {
            val f = Fixture(route)
            val result = f.experiments.run(live)
            assertEquals(1, f.approvals)
            assertEquals(route, result["route"])
            assertEquals("verified", result["rollback"])
            assertEquals(-10, result["variantMinusBaselineTokens"])
            assertFalse(AgentJson.write(result).contains("private"))
            assertFalse(AgentJson.write(f.trace.read("a")).contains("private"))
            assertEquals(3, f.requests.size)
            val (a, b, restored) = f.requests
            assertEquals(f.original, a.toolsRawJson)
            assertTrue(a.toolsRawJson!!.contains("inspect_context"))
            assertFalse(b.toolsRawJson!!.contains("inspect_context"))
            assertTrue(b.toolsRawJson!!.contains("run_experiment"))
            assertEquals(a, b.copy(toolsRawJson = a.toolsRawJson))
            assertSame(a, restored)
            assertEquals(8, a.maxTokens)
            assertEquals(listOf("baseline", "baseline_done", "variant", "variant_done", "rollback",
                "restored", "restored_done", "verified"), f.phases())
        }
    }

    @Test fun previewDenialAndInvalidCasesNeverMakeCalls() = runBlocking {
        val f = Fixture()
        assertEquals(0, f.experiments.run(AgentArgs(emptyMap()))["calls"])
        for (bad in listOf("core", "not_a_group", "decisions")) {
            assertTrue(runCatching { f.experiments.run(AgentArgs(mapOf("group" to bad))) }.isFailure)
        }
        assertEquals(0, f.approvals)
        f.approved = false
        assertTrue(runCatching { f.experiments.run(live) }.isFailure)
        assertEquals(1, f.approvals)
        assertTrue(f.requests.isEmpty())
    }

    @Test fun failuresInAnyPhaseDoNotLeakStateOrProviderErrors() = runBlocking {
        for (phase in 1..3) {
            val f = Fixture()
            f.during = { if (it == phase) error("private") }
            val error = runCatching { f.experiments.run(live) }.exceptionOrNull()
            assertTrue(error is AgentArgError)
            assertFalse(error.toString().contains("private"))
            assertEquals(phase, f.requests.size)
            assertEquals("failed", f.phases().last())
            if (phase >= 2) assertTrue("rollback" in f.phases())
            f.during = {}
            f.experiments.run(live)
            assertEquals(f.original, f.requests[phase].toolsRawJson)
        }
    }

    @Test fun cancellationRollsBackWithoutAnotherCallAndRejectsConcurrency() = runBlocking {
        val f = Fixture()
        val entered = CompletableDeferred<Unit>()
        f.during = { if (it == 2) { entered.complete(Unit); awaitCancellation() } }
        val job = launch { f.experiments.run(live) }
        entered.await()
        assertTrue(runCatching { f.experiments.run(live) }.exceptionOrNull() is AgentArgError)
        job.cancelAndJoin()
        assertEquals(listOf("rollback", "cancelled"), f.phases().takeLast(2))
        assertEquals(2, f.requests.size)
        f.experiments.run(live)
        assertEquals(f.original, f.requests[2].toolsRawJson)
    }

    @Test fun timeoutAndRouteChangesAreFailClosed() = runBlocking {
        val f = Fixture(timeout = 500)
        f.during = { if (it == 2) awaitCancellation() }
        assertTrue(runCatching { f.experiments.run(live) }.exceptionOrNull() is AgentArgError)
        assertEquals(listOf("rollback", "failed"), f.phases().takeLast(2))
        val changed = Fixture()
        changed.during = { changed.valid = false }
        assertTrue(runCatching { changed.experiments.run(live) }.isFailure)
        assertEquals(1, changed.requests.size)
        val moved = Fixture()
        moved.during = { if (it == 2) moved.owner = "b" }
        assertTrue(runCatching { moved.experiments.run(live) }.isFailure)
        assertEquals(2, moved.requests.size)
        assertEquals("no_trace", moved.trace.read("b")["status"])
    }

    @Test fun promptOnlyChangesTextAndMissingOrDriftingUsageIsNotASaving() = runBlocking {
        for (missing in listOf(true, false)) {
            val f = Fixture()
            f.missing = missing
            f.drift = true
            val result = f.experiments.run(AgentArgs(mapOf("mode" to "live", "kind" to "prompt_size")))
            assertNull(result["variantMinusBaselineTokens"])
            val (a, b, restored) = f.requests
            assertEquals(a, b.copy(messages = a.messages))
            assertNotEquals(a.messages, b.messages)
            assertSame(a, restored)
        }
    }
}

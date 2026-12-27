package com.mobiinfer.demo.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NeuronToolsTest {
    private var session = 7L
    private var calls = 0
    private var edits = intArrayOf()
    private val labOps = mutableListOf<Pair<String, String>>()
    private val tools = NeuronTools(
        model = { "local-test" },
        session = { session },
        run = { id, prompt, plan ->
            calls++
            assertEquals(session, id)
            assertEquals("a b", prompt)
            edits = plan
            if (plan.isEmpty()) {
                floatArrayOf(1f, 0f, -1f, 2f, 1f, Float.NaN, 1f, 0f, 3f, 0f, -4f, 2f)
            } else {
                """{"base":"x","test":"y","distance":0.25,"tokens":[[8,"x",0.5,0.25]],
                   "layers":[[0,0.0],[1,0.125]],"hits":[[-4,-4,0,42]]}""".toByteArray()
            }
        },
        runJson = { _, op, payload ->
            labOps += op to payload
            """{"ok":true,"op":"$op","lab_epoch":1}"""
        },
    ).all
    private val inspect = tools.first { it.name == "inspect_neurons" }
    private val compare = tools.first { it.name == "compare_neurons" }
    private val labTool = tools.first { it.name == "neuron_lab" }
    private val prompt = """{"prompt":"a b"}"""
    private val off = """{"layer":1,"slot":0,"index":1,"gain":"off"}"""
    private fun comparison(vararg changes: String) =
        """{"prompt":"a b","session":7,"changes":[${changes.joinToString()}]}"""

    private suspend fun AgentTool.call(json: String): String {
        val args = AgentJson.parseObject(json)
        assertNull(JsonSchema.validate(schema, args))
        return execute(ToolCallContext("c", AgentArgs(args)) {}).text
    }

    @Test fun loadInspectAndCompareInOneConversation() = runBlocking {
        val loaded = LoadedTools()
        lateinit var catalog: ToolCatalog
        val load = LoadToolsTool({ catalog }, loaded)
        val labTools = tools + RuntimeInspector.definitions { _, _ -> error("unused") }
            .filter { it.name == "prepare_neuron_lab" }
        catalog = ToolCatalog({ labTools + load.create() }, { true }, loaded)
        catalog.sessionId = { "one" }
        assertTrue(catalog.current().single().description.contains("neurons"))
        assertTrue(load.create().call("""{"group":"neurons"}""").contains("inspect_neurons"))
        assertEquals(ToolGroups.NEURONS.tools, labTools.map { it.name }.toSet())
        assertTrue(labTools.all { it.executionMode == ToolExecutionMode.SEQUENTIAL && it in catalog.current() })
        val row = AgentJson.parseObject(inspect.call(prompt))
        assertEquals(7L, row["session"])
        assertEquals("local-test", row["localModel"])
        assertEquals(1L, row["layer"])
        assertEquals(0L, row["slot"])
        assertEquals(true, row["truncated"])
        assertEquals(mapOf("index" to 1L, "value" to -4.0), (row["strongest"] as List<*>).first())
        val result = AgentJson.parseObject(compare.call(comparison(off)))
        assertArrayEquals(intArrayOf(1, 0, 1, 0), edits)
        assertEquals("x", result["baseline"])
        assertEquals("y", result["modified"])
        assertEquals(0.25, result["totalVariation"])
        assertEquals(42L, ((result["changes"] as List<*>).first() as Map<*, *>)["expert"])
        assertEquals(2, calls)
        catalog.sessionId = { "two" }
        assertFalse(inspect in catalog.current())
    }

    @Test fun runtimeCanLoadInspectCompareAndAnswerInOneRun() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            val loaded = LoadedTools()
            lateinit var catalog: ToolCatalog
            val load = LoadToolsTool({ catalog }, loaded)
            catalog = ToolCatalog({ tools + load.create() }, { true }, loaded)
            var step = 0
            val llm = AgentLlmClient { request, _ ->
                fun call(name: String, json: String): AgentMessage.Assistant {
                    check(request.tools.any { it.name == name })
                    return AgentMessage.Assistant(
                        listOf(ContentBlock.ToolCall("step-$step", name, json)),
                        stopReason = StopReason.TOOL_USE,
                    )
                }
                when (++step) {
                    1 -> call("load_tools", """{"group":"neurons"}""")
                    2 -> call("inspect_neurons", prompt)
                    3 -> call("compare_neurons", comparison(off))
                    else -> AgentMessage.Assistant(listOf(ContentBlock.Text("Done")))
                }
            }
            var served = emptyList<String>()
            val runtime = AgentRuntime(
                llm, scope, { catalog.current().also { served = it.map { tool -> tool.name } } }, { "be brief" },
                toolsChanged = { catalog.current().map { it.name } != served },
            )
            catalog.sessionId = { runtime.currentSessionId }
            assertTrue(runtime.start(emptyList(), userMessage("Test one neuron"), sessionId = "lab"))
            val result = withTimeout(10_000) { runtime.snapshot.first { it?.finished == true } }
            assertFalse(result!!.items.any { it is RunItem.ToolCall && it.isError })
            assertEquals(4, step)
            assertEquals(2, calls)
        } finally {
            scope.cancel()
        }
    }

    @Test fun denseRowAndNonFiniteValueAreReportedSafely() = runBlocking {
        val row = AgentJson.parseObject(inspect.call("""{"prompt":"a b","layer":0,"index":1}"""))
        assertEquals(1L, row["nonFinite"])
        assertNull(row["slot"])
        assertNull(row["value"])
        assertTrue(runCatching { inspect.call("""{"prompt":"a b","slot":2}""") }.exceptionOrNull() is AgentArgError)
    }

    @Test fun rejectInvalidPlansAndStaleSessionsBeforeRunning() = runBlocking {
        for (invalid in listOf(comparison(), comparison(*Array(9) { off }), comparison(off.replace("off", "unknown")),
            comparison(off.replace("1", "-1")))) {
            assertTrue(JsonSchema.validate(compare.schema, AgentJson.parseObject(invalid)) != null)
        }
        assertTrue(runCatching { compare.call(comparison(off, off)) }.exceptionOrNull() is AgentArgError)
        session++
        assertTrue(runCatching { compare.call(comparison(off)) }.exceptionOrNull() is AgentArgError)
        session = 0
        assertTrue(runCatching { inspect.call(prompt) }.exceptionOrNull() is AgentArgError)
        assertEquals(0, calls)
    }

    @Test fun onlineOnlyChatDoesNotProbeAnUnloadedNativeLibrary() = runBlocking {
        var probed = false
        val tool = NeuronTools({ null }, { probed = true; 0L }) { _, _, _ -> error("unused") }.all.first()
        assertTrue(runCatching { tool.call(prompt) }.exceptionOrNull() is AgentArgError)
        assertFalse(probed)
    }

    @Test fun errorsAndCancellationAreDistinct() = runBlocking {
        for (reason in listOf("busy", "route", "prompt", "unavailable", "stale", "cancel")) {
            val tool = NeuronTools({ "local" }, { session }) { _, _, _ ->
                when (reason) {
                    "stale" -> { session++; floatArrayOf() }
                    "cancel" -> throw CancellationException()
                    else -> error(reason)
                }
            }.all.first()
            val e = runCatching { tool.call(prompt) }.exceptionOrNull()
            if (reason == "cancel") assertTrue(e is CancellationException) else assertTrue(e is AgentArgError)
            if (reason == "busy") assertTrue(e!!.message!!.contains("busy"))
            if (reason == "stale") assertTrue(e!!.message!!.contains("changed"))
        }
    }

    @Test fun unifiedNeuronLabToolDispatchesResearchAndReset() = runBlocking {
        val probeOut = AgentJson.parseObject(
            labTool.call("""{"op":"probe","payload":{"prompt":"a b","logit_lens_top_k":5}}"""),
        )
        assertEquals(true, probeOut["ok"])
        assertEquals("probe", labOps.last().first)

        // Hard reset works even when session id is 0 (recovering a stuck runtime).
        session = 0
        val resetOut = AgentJson.parseObject(labTool.call("""{"op":"reset"}"""))
        assertEquals(true, resetOut["ok"])
        assertEquals("reset", labOps.last().first)
    }
}

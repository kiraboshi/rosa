package com.mobiinfer.demo.agent

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RuntimeInspectorTest {
    @Test fun preflightNeverTouchesJniBeforeReady() {
        fun check(state: String, loaded: Boolean, installed: Boolean) =
            LabReady.check(state, loaded, installed) { error("unexpected JNI") }
        assertEquals(LabReady.MODEL_NOT_INSTALLED, check("initialized", false, false))
        assertEquals(LabReady.LOCAL_MODEL_NOT_LOADED, check("initialized", false, true))
        assertEquals(LabReady.ENGINE_BUSY, check("loading", false, true))
        assertEquals(LabReady.ENGINE_BUSY, check("generating", true, true))
        assertEquals(LabReady.ENGINE_ERROR, check("error", true, true))
        assertEquals(LabReady.NO_LAB_SESSION, LabReady.check("ready", true, true) { 0 })
        assertEquals(LabReady.READY, LabReady.check("ready", true, true) { 3 })
    }

    @Test fun nativeReadinessRequiresAResponsiveLab() = runBlocking {
        assertEquals(LabReady.LAB_UNAVAILABLE, LabReady.READY.verify { error("unavailable") })
        assertEquals(LabReady.ENGINE_BUSY, LabReady.READY.verify { error("busy") })
        assertEquals(LabReady.READY, LabReady.READY.verify { })
        assertEquals(LabReady.NO_LAB_SESSION, LabReady.READY.verify { throw UnsatisfiedLinkError() })
        assertEquals(LabReady.LOCAL_MODEL_NOT_LOADED, LabReady.LOCAL_MODEL_NOT_LOADED.verify { fail("unexpected JNI") })
        val thrown = runCatching { LabReady.READY.verify { throw kotlinx.coroutines.CancellationException() } }
        assertTrue(thrown.exceptionOrNull() is kotlinx.coroutines.CancellationException)
    }

    @Test fun tracesAreBoundedAndNeverReplayContentAcrossChats() = runBlocking {
        val trace = RuntimeTrace()
        trace.begin("a")
        val request = AgentLlmRequest("private prompt", listOf(userMessage("private chat")), emptyList())
        trace.infer("a", request) {
            val observer = checkNotNull(kotlin.coroutines.coroutineContext[RouteObserver])
            observer.record(true, false)
            observer.record(false, true)
            AgentMessage.Assistant(usage = TokenUsage(20, 5))
        }
        assertEquals("phone", trace.executing("a"))
        trace.event("a", AgentEvent.ToolExecutionStart("private id", "private bogus name", "private input"))
        trace.event("a", AgentEvent.ToolExecutionEnd("private id", "private bogus name",
            AgentToolResult.text("private output", ToolFailure("INVALID_ARGUMENTS")), true))
        val read = trace.read("a")
        val encoded = AgentJson.write(read)
        assertFalse(encoded.contains("private"))
        assertTrue(encoded.contains("fallback\":true"))
        assertTrue(encoded.contains("input\":20"))
        assertEquals("no_trace", trace.read("b", read["trace"] as String)["status"])
        assertEquals(1, (trace.read("a", errors = true)["events"] as List<*>).size)
        trace.end("a", false)
        trace.begin("a")
        assertEquals(read["trace"], trace.read("a", "previous")["trace"])
        repeat(150) { trace.changed(if (it % 2 == 0) "ready" else "loading") }
        assertEquals(96, (trace.read("a", limit = 96)["events"] as List<*>).size)
        assertEquals(10, trace.lifecycle().size)
        assertTrue(trace.display("b").isEmpty())
        trace.end("a", false)
        assertTrue("baseline" in trace.compare("a"))
        assertFalse("baseline" in trace.compare("b"))
        repeat(16) { trace.begin("b") }
        assertEquals("no_trace", trace.read("a")["status"])
    }

    @Test fun packagedSourceIsAllowlistedAndReadInBoundedPages() {
        val source = SourceIndex {
            when (it) {
                "index" -> "Lab\tagent/Lab.kt\t102"
                "Lab" -> "fun inspect() { }\n" + "inspect()\n".repeat(101)
                else -> error("unexpected file")
            }.byteInputStream()
        }
        assertTrue(source.query("list", null, null, 1).contains("agent/Lab.kt"))
        assertTrue(source.query("symbol", null, "inspect", 1).startsWith("Lab:1"))
        assertTrue(source.query("callers", null, "inspect", 1).startsWith("Lab:2"))
        assertTrue(source.query("read", "Lab.kt", null, 7).contains("continue at Lab:52"))
        assertThrows(AgentArgError::class.java) { source.query("read", "../private", null, 1) }
    }

    @Test fun contextIsMeasuredPerRequestWithoutSavingContent() = runBlocking {
        val t = RuntimeTrace()
        t.begin("a")
        t.assembled(2, 3, 1)
        val tools = RuntimeInspector.definitions { _, _ -> error("never executes") }
        val req = AgentLlmRequest("secret", listOf(
            userMessage("secret", listOf(ContentBlock.Image("secret", "image/png"))),
            AgentMessage.Assistant(listOf(ContentBlock.Thinking("secret"), ContentBlock.ToolCall("secret", "secret", "secret"))),
            AgentMessage.ToolResult("secret", "secret", listOf(ContentBlock.Text("secret")))), tools)
        t.infer("a", req, 12345) {
            t.firstDelta("a")
            t.firstDelta("a")
            AgentMessage.Assistant(usage = TokenUsage(2000, 25, 2025, 100))
        }
        val context = t.context("a")
        assertFalse(AgentJson.write(context).contains("secret"))
        assertEquals(12345, context["configuredWindowTokens"])
        assertEquals(1, context["images"])
        assertEquals(6, context["argumentChars"])
        assertEquals(6, context["reasoningChars"])
        assertEquals(mapOf("user" to 6, "toolResult" to 6), context["textChars"])
        assertEquals(100, (context["usage"] as Map<*, *>)["cachedTokens"])
        val full = JsonSchema.toolDefinitionsJson(tools).length
        assertEquals(full, context["toolJsonChars"])
        val remaining = tools.filterNot { it.name in ToolGroups.INTROSPECTION.tools }
        assertEquals(full - JsonSchema.toolDefinitionsJson(remaining).length,
            (context["toolJsonCharsSavedIfOmitted"] as Map<*, *>)["introspection"])
        assertEquals(1, (t.read("a")["events"] as List<*>).count { (it as Map<*, *>)["step"] == "first_delta" })
        assertEquals("no_trace", t.context("b", context["trace"] as String)["status"])
        t.compacted(10, 3, true)
        t.infer("a", AgentLlmRequest("", emptyList(), emptyList())) { AgentMessage.Assistant() }
        assertNull(t.context("a")["usage"])
        assertEquals(0, t.context("a")["toolJsonChars"])
        assertEquals(1, t.context("a")["compactions"])
        t.end("a", false)
        t.begin("a")
        assertEquals(2, t.context("a", "previous")["request"])
        assertEquals("no_request", t.context("a")["status"])
    }

    @Test fun groupsAndCapabilitiesAreConversationScoped() {
        val tools = RuntimeInspector.definitions { _, _ -> error("not invoked") }
        val catalog = ToolCatalog({ tools }, { true })
        catalog.sessionId = { "a" }
        assertEquals("GROUP_NOT_LOADED", catalog.explain("runtime_state")["status"])
        catalog.loaded.load("a", "introspection")
        assertEquals("OFFERED", catalog.explain("runtime_state")["status"])
        assertEquals(ToolGroups.INTROSPECTION.tools, catalog.current().map { it.name }.toSet())
        assertEquals("GROUP_NOT_LOADED", catalog.explain("prepare_neuron_lab")["status"])
        catalog.sessionId = { "b" }
        assertTrue(catalog.current().isEmpty())
    }
}

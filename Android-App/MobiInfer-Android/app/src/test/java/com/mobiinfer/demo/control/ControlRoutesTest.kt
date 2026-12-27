package com.mobiinfer.demo.control

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Every route with a world that writes down what it was asked. */
class ControlRoutesTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    /** Answers `{"ok":true}` to everything and notes each call by name and arguments. */
    private class Fake : ControlWorld {
        val calls = ArrayList<String>()

        private fun note(name: String, vararg args: Any?): Map<String, Any?> {
            calls += name + args.joinToString(prefix = "(", postfix = ")")
            return mapOf("ok" to true)
        }

        override suspend fun state() = note("state")
        override suspend fun engine() = note("engine")
        override suspend fun calls(limit: Int): List<Any?> {
            note("calls", limit)
            return emptyList()
        }
        override suspend fun models() = note("models")
        override suspend fun servers() = note("servers")
        override suspend fun logs(source: String, limit: Int, query: String?) = note("logs", source, limit, query)
        override suspend fun engineLoad(modelId: String?) = note("engineLoad", modelId)
        override suspend fun engineUnload() = note("engineUnload")
        override suspend fun engineCancel() = note("engineCancel")
        override suspend fun engineClearContext() = note("engineClearContext")
        override suspend fun modelSelect(modelId: String) = note("modelSelect", modelId)
        override suspend fun serverSet(which: String, on: Boolean?, port: Int?, lan: Boolean?, key: String?, open: Boolean) =
            note("serverSet", which, on, port, lan, key, open)
        override suspend fun conversations() = note("conversations")
        override suspend fun conversation(id: String) = note("conversation", id)
        override suspend fun conversationCreate() = note("conversationCreate")
        override suspend fun conversationRename(id: String, title: String) = note("conversationRename", id, title)
        override suspend fun conversationDelete(id: String) = note("conversationDelete", id)
        override suspend fun conversationOpen(id: String) = note("conversationOpen", id)
        override suspend fun chatSend(conversation: String?, text: String, via: String) = note("chatSend", conversation, text, via)
        override suspend fun stop() = note("stop")
        override suspend fun agentContext(conversation: String?, trace: String?) = note("agentContext", conversation, trace)
        override suspend fun agentRun() = note("agentRun")
        override suspend fun agentEvents(limit: Int, conversation: String?) = note("agentEvents", limit, conversation)
        override suspend fun agentTools() = note("agentTools")
        override suspend fun agentPrompt() = note("agentPrompt")
        override suspend fun agentSetPrompt(text: String, append: Boolean) = note("agentSetPrompt", text, append)
        override suspend fun agentSteer(text: String) = note("agentSteer", text)
        override suspend fun agentAbort() = note("agentAbort")
        override suspend fun agentCall(tool: String, args: Map<String, Any?>) = note("agentCall", tool, args)
        override suspend fun agentLoadToolGroup(group: String) = note("agentLoadToolGroup", group)
        override suspend fun decisions() = note("decisions")
        override suspend fun decisionSetEnabled(name: String, on: Boolean) = note("decisionSetEnabled", name, on)
        override suspend fun decisionTry(name: String, kind: String, text: String) = note("decisionTry", name, kind, text)
        override fun consents() = note("consents")
        override suspend fun consentSet(capability: String, consent: String) = note("consentSet", capability, consent)
        override fun questions() = note("questions")
        override suspend fun questionAnswer(id: String, choice: String) = note("questionAnswer", id, choice)
        override fun settings() = note("settings")
        override suspend fun settingsPatch(changes: Map<String, Any?>) = note("settingsPatch", changes)
        override suspend fun screen() = note("screen")
        override suspend fun screenTree(format: String): Any? = note("screenTree", format)
        override suspend fun screenScreenshot(maxEdge: Int): Reply = note("screenScreenshot", maxEdge).let { Reply.Bytes(200, "image/png", byteArrayOf(1)) }
        override suspend fun screenOpen(screen: String, conversation: String?) = note("screenOpen", screen, conversation)
        override suspend fun screenClick(id: String?, text: String?, node: Int?, long: Boolean) = note("screenClick", id, text, node, long)
        override suspend fun screenType(id: String?, node: Int?, text: String, replace: Boolean) = note("screenType", id, node, text, replace)
        override suspend fun screenScroll(direction: String, node: Int?) = note("screenScroll", direction, node)
        override suspend fun screenGesture(x1: Int, y1: Int, x2: Int, y2: Int, milliseconds: Int) = note("screenGesture", x1, y1, x2, y2, milliseconds)
        override suspend fun screenBack() = note("screenBack")
        override suspend fun screenBubble(on: Boolean) = note("screenBubble", on)
        override fun control() = note("control")
        override fun controlAudit(limit: Int): Map<String, Any?> {
            note("controlAudit", limit)
            return mapOf("lines" to emptyList<String>())
        }
        override suspend fun controlRotate() = note("controlRotate")
        override suspend fun controlOff() = note("controlOff")
    }

    private val world = Fake()
    private val routes = ControlRoutes(world)

    /** As the listener would answer it: a fault from the world becomes the reply a caller gets. */
    private fun call(method: String, target: String, body: String? = null): Reply = runBlocking {
        try {
            routes.handle(ControlRequest(method, target.substringBefore('?'), queryOf(target), emptyMap(), body?.toByteArray() ?: ByteArray(0)))
        } catch (e: Fault) {
            Reply.Json(e.status, faultBody(e))
        }
    }

    private fun queryOf(target: String): Map<String, String> {
        val raw = target.substringAfter('?', )
        if (raw.isEmpty()) return emptyMap()
        return raw.split('&').associate { piece -> piece.substringBefore('=') to piece.substringAfter('=', ) }
    }

    private fun json(reply: Reply): String = (reply as Reply.Json).body

    @Test
    fun inspectionRoutesShareControlReadsAndBoundQueries() {
        assertTrue(json(call("GET", "/v1/inspect")).contains("/v1/servers"))
        assertTrue(json(call("GET", "/v1/inspect?component=services")).contains("services"))
        assertEquals("servers()", world.calls.last())
        assertTrue(json(call("GET", "/v1/timeline")).contains("events"))
        for (url in listOf("/v1/inspect?component=logs", "/v1/inspect?watchMs=3001", "/v1/timeline?limit=65")) {
            assertEquals(400, (call("GET", url) as Reply.Json).status)
        }
    }

    @Test
    fun everyReadReachesItsOwnPart() {
        for ((target, name) in listOf(
            "/v1/state" to "state()", "/v1/engine" to "engine()", "/v1/calls?limit=5" to "calls(5)", "/v1/calls" to "calls(20)",
            "/v1/models" to "models()", "/v1/servers" to "servers()", "/v1/logs?source=pipeline&q=boom" to "logs(pipeline, 200, boom)",
            "/v1/agent/context?conversation=chat&trace=previous" to "agentContext(chat, previous)",
            "/v1/agent/run" to "agentRun()", "/v1/agent/events?limit=3" to "agentEvents(3, null)",
            "/v1/agent/tools" to "agentTools()", "/v1/agent/prompt" to "agentPrompt()", "/v1/decisions" to "decisions()",
            "/v1/consents" to "consents()", "/v1/questions" to "questions()", "/v1/settings" to "settings()", "/v1/screen" to "screen()",
            "/v1/screen/tree?format=text" to "screenTree(text)", "/v1/screen/tree" to "screenTree(json)",
            "/v1/control" to "control()",
            "/v1/control/audit?limit=7" to "controlAudit(7)",
        )) {
            world.calls.clear()
            val reply = call("GET", target)
            assertEquals(target, 200, (reply as Reply.Json).status)
            assertEquals(target, if (target.startsWith("/v1/calls")) """{"calls":[]}""" else if (target.startsWith("/v1/control/audit")) """{"lines":[]}""" else """{"ok":true}""", json(reply))
            assertEquals(target, listOf(name), world.calls)
        }
        world.calls.clear()
        call("GET", "/v1/logs?source=runtime")
        assertEquals(listOf("logs(runtime, 200, null)"), world.calls)
    }

    /** One request and the call it should become. */
    private data class Asking(val method: String, val target: String, val body: String, val name: String)

    @Test
    fun everyChangeReachesItsOwnPartWithWhatWasAsked() {
        for ((method, target, body, name) in listOf(
            Asking("POST", "/v1/engine/load", """{"id":"m1"}""", "engineLoad(m1)"),
            Asking("POST", "/v1/engine/load", "{}", "engineLoad(null)"),
            Asking("POST", "/v1/engine/unload", "{}", "engineUnload()"),
            Asking("POST", "/v1/engine/cancel", "", "engineCancel()"),
            Asking("POST", "/v1/engine/context/clear", "", "engineClearContext()"),
            Asking("POST", "/v1/models/select", """{"id":"m2"}""", "modelSelect(m2)"),
            Asking("POST", "/v1/conversations", "", "conversationCreate()"),
            Asking("PATCH", "/v1/conversations/c1", """{"title":"Notes"}""", "conversationRename(c1, Notes)"),
            Asking("DELETE", "/v1/conversations/c1", "", "conversationDelete(c1)"),
            Asking("POST", "/v1/conversations/c1/open", "", "conversationOpen(c1)"),
            Asking("POST", "/v1/chat", """{"text":"hi"}""", "chatSend(null, hi, auto)"),
            Asking("POST", "/v1/chat", """{"conversation":"c1","text":"hi","via":"screen"}""", "chatSend(c1, hi, screen)"),
            Asking("POST", "/v1/stop", "", "stop()"),
            Asking("PUT", "/v1/agent/prompt", """{"text":"be kind","append":true}""", "agentSetPrompt(be kind, true)"),
            Asking("PUT", "/v1/agent/prompt", """{"text":"be kind"}""", "agentSetPrompt(be kind, false)"),
            Asking("POST", "/v1/agent/steer", """{"text":"more"}""", "agentSteer(more)"),
            Asking("POST", "/v1/agent/abort", "", "agentAbort()"),
            Asking("POST", "/v1/agent/call", """{"tool":"read_file","args":{"path":"a"}}""", "agentCall(read_file, {path=a})"),
            Asking("POST", "/v1/agent/call", """{"tool":"list_files"}""", "agentCall(list_files, {})"),
            Asking("POST", "/v1/agent/tools/load", """{"group":"plugins"}""", "agentLoadToolGroup(plugins)"),
            Asking("PATCH", "/v1/decisions/tool-failed", """{"on":false}""", "decisionSetEnabled(tool-failed, false)"),
            Asking("POST", "/v1/decisions/tool-failed/try", """{"kind":"tool_finished","text":"[failed] x"}""", "decisionTry(tool-failed, tool_finished, [failed] x)"),
            Asking("PATCH", "/v1/consents/shell", """{"consent":"deny"}""", "consentSet(shell, deny)"),
            Asking("POST", "/v1/questions/q7/answer", """{"choice":"once"}""", "questionAnswer(q7, once)"),
            Asking("PATCH", "/v1/settings", """{"chat.thinking":false,"online.model":"m"}""", "settingsPatch({chat.thinking=false, online.model=m})"),
            Asking("POST", "/v1/servers/local", """{"on":true,"port":8090,"key":"k"}""", "serverSet(local, true, 8090, null, k, false)"),
            Asking("POST", "/v1/servers/image", """{"on":false}""", "serverSet(image, false, null, null, null, false)"),
            Asking("POST", "/v1/screen/open", """{"screen":"chat","conversation":"c1"}""", "screenOpen(chat, c1)"),
            Asking("POST", "/v1/screen/click", """{"id":"btn_send"}""", "screenClick(btn_send, null, null, false)"),
            Asking("POST", "/v1/screen/click", """{"text":"Send","long":true}""", "screenClick(null, Send, null, true)"),
            Asking("POST", "/v1/screen/click", """{"node":12}""", "screenClick(null, null, 12, false)"),
            Asking("POST", "/v1/screen/type", """{"id":"et_input","text":"hello"}""", "screenType(et_input, null, hello, true)"),
            Asking("POST", "/v1/screen/type", """{"text":"more","replace":false}""", "screenType(null, null, more, false)"),
            Asking("POST", "/v1/screen/scroll", """{"direction":"bottom"}""", "screenScroll(bottom, null)"),
            Asking("POST", "/v1/screen/gesture", """{"x1":5,"y1":6,"x2":7,"y2":8,"milliseconds":250}""", "screenGesture(5, 6, 7, 8, 250)"),
            Asking("POST", "/v1/screen/gesture", "{}", "screenGesture(0, 0, 0, 0, 300)"),
            Asking("POST", "/v1/screen/back", "", "screenBack()"),
            Asking("POST", "/v1/screen/bubble", """{"on":true}""", "screenBubble(true)"),
            Asking("POST", "/v1/control/rotate", "", "controlRotate()"),
            Asking("POST", "/v1/control/off", "", "controlOff()"),
        )) {
            world.calls.clear()
            val reply = call(method, target, body)
            assertEquals("$method $target", 202, (reply as Reply.Json).status)
            assertEquals("$method $target", listOf(name), world.calls)
        }
    }

    @Test
    fun aRouteThatIsNotThereIsNotFoundAndAWrongWayOfAskingSaysTheRightOnes() {
        assertEquals(404, call("GET", "/v1/nowhere").let { (it as Reply.Json).status })
        val wrong = call("POST", "/v1/state") as Reply.Json
        assertEquals("""{"error":{"code":"method_not_allowed","message":"POST is not allowed on /v1/state.","allow":"GET"}}""", wrong.body)
        val both = call("POST", "/v1/agent/prompt")
        assertEquals(405, (both as Reply.Json).status)
        assertTrue(both.body.contains("\"allow\":\"GET, PUT\""))
        assertTrue(world.calls.isEmpty())
    }

    @Test
    fun aBodyThatIsNotAnObjectOrMissesWhatItNeedsIsRefused() {
        assertEquals(400, (call("POST", "/v1/chat", "not json") as Reply.Json).status)
        assertTrue(json(call("POST", "/v1/chat", "[1,2]")).contains("invalid_json"))
        assertTrue(json(call("POST", "/v1/chat", "{}")).contains("\"invalid_field\""))
        assertTrue(json(call("POST", "/v1/chat", "{}")).contains("\"field\":\"text\""))
        assertTrue(json(call("POST", "/v1/chat", """{"text":"   "}""")).contains("empty"))
        assertTrue(json(call("POST", "/v1/chat", """{"text":5}""")).contains("must be text"))
        assertTrue(json(call("GET", "/v1/calls?limit=0")).contains("between 1 and 200"))
        assertTrue(json(call("GET", "/v1/calls?limit=x")).contains("whole number"))
        assertTrue(json(call("POST", "/v1/screen/click", """{"node":"twelve"}""")).contains("whole number"))
        assertTrue(json(call("POST", "/v1/agent/call", """{"tool":"x","args":[1]}""")).contains("must be an object"))
        assertTrue(world.calls.isEmpty())
    }

    @Test
    fun aParametersValueIsDecodedAndTheTrailingSlashIsNothing() {
        call("GET", "/v1/conversations/a%20b")
        assertEquals(listOf("conversation(a b)"), world.calls)
        world.calls.clear()
        call("GET", "/v1/state/")
        assertEquals(listOf("state()"), world.calls)
    }

    @Test
    fun aScreenshotComesBackAsItIs() {
        val reply = call("GET", "/v1/screen/screenshot")
        assertTrue(reply is Reply.Bytes)
        assertEquals("image/png", (reply as Reply.Bytes).type)
    }

    @Test
    fun theAuditHoldsWhatWasChangedAndNotWhatWasRead() {
        val audit = ControlAudit(tempFolder.newFolder())
        val audited = ControlRoutes(world, audit)
        suspend fun go(method: String, path: String) {
            audited.handle(ControlRequest(method, path, emptyMap(), emptyMap(), "{}".toByteArray()))
        }
        runBlocking {
            go("GET", "/v1/state")
            go("PATCH", "/v1/settings")
            go("POST", "/v1/stop")
        }
        val lines = audit.read(100)
        assertEquals(2, lines.size)
        assertTrue(lines[0].contains(""""method":"PATCH"""") && lines[0].contains(""""path":"/v1/settings"""") && lines[0].contains(""""status":202"""))
        assertTrue(lines[1].contains("\"control_request\"") && lines[1].contains(""""method":"POST""""))
        assertFalse(lines.any { it.contains("/v1/state") })
    }

    @Test
    fun aRefusedChangeIsInTheAuditToo() {
        val audit = ControlAudit(tempFolder.newFolder())
        val refusing = object : ControlWorld {
            override suspend fun stop(): Map<String, Any?> = throw Fault(409, "busy", "A run is going.")
        }
        // The routes let a fault through for the listener to answer, after writing it down.
        val fault = runBlocking {
            try {
                ControlRoutes(refusing, audit).handle(ControlRequest("POST", "/v1/stop", emptyMap(), emptyMap(), "{}".toByteArray()))
                null
            } catch (e: Fault) {
                e
            }
        }
        assertEquals(409, fault?.status)
        val lines = audit.read(100)
        assertEquals(1, lines.size)
        assertTrue(lines[0].contains(""""status":409"""))
        assertFalse(lines[0].contains("A run is going"))
    }

    @Test
    fun aStreamWithoutAProbeSaysSo() = runBlocking {
        val written = ArrayList<String>()
        ControlRoutes(world).stream(ControlRequest("GET", "/v1/events", emptyMap(), emptyMap(), ByteArray(0))) { written += it }
        assertEquals(1, written.size)
        assertTrue(written[0].contains("\"unavailable\""))
    }
}

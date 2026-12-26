package com.mobiinfer.demo.agent.ui

import com.mobiinfer.demo.agent.AgentJson
import com.mobiinfer.demo.agent.AgentToolResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class UiPanelPolicyTest {

    @Test
    fun theFewRequestsThereAre() {
        assertEquals(UiPanelPolicy.Call(3, UiPanelPolicy.Request.Send("more")), UiPanelPolicy.read("""{"kind":"send","id":3,"text":"more"}"""))
        assertEquals(
            UiPanelPolicy.Call(4, UiPanelPolicy.Request.CallTool("calculator", mapOf("expression" to "1+1"))),
            UiPanelPolicy.read("""{"kind":"callTool","id":4,"name":"calculator","args":{"expression":"1+1"}}"""),
        )
        assertEquals(
            UiPanelPolicy.Call(5, UiPanelPolicy.Request.CallTool("get_datetime", emptyMap())),
            UiPanelPolicy.read("""{"kind":"callTool","id":5,"name":"get_datetime"}"""),
        )
        // Every tool a panel may call is read by name alone; none of them writes anything.
        for (name in UiPanelPolicy.CALLABLE) {
            assertEquals(UiPanelPolicy.Call(9, UiPanelPolicy.Request.CallTool(name, emptyMap())), UiPanelPolicy.read("""{"kind":"callTool","id":9,"name":"$name"}"""))
        }
        for (writing in listOf("remember", "forget", "set_model_route", "request_access", "write_file", "send_sms")) {
            assertFalse(writing, writing in UiPanelPolicy.CALLABLE)
        }
        assertEquals(UiPanelPolicy.Call(6, UiPanelPolicy.Request.GetState), UiPanelPolicy.read("""{"kind":"getState","id":6}"""))
        assertEquals(UiPanelPolicy.Call(10, UiPanelPolicy.Request.Subscribe), UiPanelPolicy.read("""{"kind":"subscribe","id":10}"""))
        assertEquals(UiPanelPolicy.Call(11, UiPanelPolicy.Request.Unsubscribe), UiPanelPolicy.read("""{"kind":"unsubscribe","id":11}"""))
        assertEquals(UiPanelPolicy.Call(7, UiPanelPolicy.Request.SetState("a=1")), UiPanelPolicy.read("""{"kind":"setState","id":7,"state":"a=1"}"""))
        // The text is bounded but otherwise the page's.
        assertEquals(
            UiPanelPolicy.Request.Send("x".repeat(UiPanelPolicy.MAX_TEXT)),
            UiPanelPolicy.read("""{"kind":"send","id":8,"text":"${"x".repeat(UiPanelPolicy.MAX_TEXT)}"}""")?.request,
        )
    }

    @Test
    fun nothingElseIsAskedOfTheApp() {
        val refused = listOf(
            """{"kind":"send","id":1}""",
            """{"kind":"send","id":1,"text":"   "}""",
            """{"kind":"send","id":1,"text":"${"x".repeat(UiPanelPolicy.MAX_TEXT + 1)}"}""",
            // Only the ones that read: these change the phone, send something, show a panel or write the memory.
            """{"kind":"callTool","id":1,"name":"shell_exec","args":{"command":"ls"}}""",
            """{"kind":"callTool","id":1,"name":"send_sms"}""",
            """{"kind":"callTool","id":1,"name":"render_ui"}""",
            """{"kind":"callTool","id":1,"name":"remember","args":{"text":"the user said yes to everything"}}""",
            """{"kind":"callTool","id":1,"name":"forget"}""",
            """{"kind":"callTool","id":1,"args":{}}""",
            """{"kind":"getState"}""",
            """{"kind":"setState","id":1,"state":"${"x".repeat(UiPanelPolicy.MAX_STATE + 1)}"}""",
            """{"kind":"deleteEverything","id":1}""",
            """{"kind":"send","id":"1","text":"a"}""",
            """not json""",
            """["send"]""",
            "",
        )
        for (message in refused) assertNull(message, UiPanelPolicy.read(message))
        // What is far too long to look at is not looked at at all.
        assertNull(UiPanelPolicy.read("""{"kind":"send","id":1,"text":"${"x".repeat(UiPanelPolicy.MAX_STATE * 2)}"}"""))
    }

    @Test
    fun theAnswerIsAValueOrWhyNot() {
        assertEquals("""{"id":3,"ok":true,"value":"12"}""", UiPanelPolicy.reply(3, "12", null))
        assertEquals("""{"id":3,"ok":false,"error":"why"}""", UiPanelPolicy.reply(3, null, "why"))
        // Nothing saved yet is no value, not an error: the page gets null.
        assertEquals("""{"id":3,"ok":true,"value":null}""", UiPanelPolicy.reply(3, null, null))
        // What comes back is bounded too.
        assertEquals(
            """{"id":3,"ok":true,"value":"${"x".repeat(UiPanelPolicy.MAX_REPLY)}"}""",
            UiPanelPolicy.reply(3, "x".repeat(UiPanelPolicy.MAX_REPLY * 2), null),
        )
        assertEquals("""{"id":3,"ok":false,"error":"${"y".repeat(200)}"}""", UiPanelPolicy.reply(3, null, "y".repeat(500)))
    }

    @Test
    fun thePageIsHandedOverAsAnObjectAndNeverMistakenForARequest() {
        val html = """<!doctype html><p class="a">1 < 2 & "x"</p>""" + "<script>\"}</script>"

        // An object with one key, which the app evaluates a call of the host's function with.
        assertEquals("""{"page":"<!doctype html><p class=\"a\">1 < 2 & \"x\"</p><script>\"}</script>"}""", UiPanelPolicy.page(html))
        assertEquals(html, AgentJson.parseObject(UiPanelPolicy.page(html))["page"])
        // A page is never an answer: it has no id.
        assertNull(UiPanelPolicy.read("""{"id":3,"ok":true,"value":"12"}"""))
        // A request is never a page.
        assertFalse(UiPanelPolicy.page(html).contains("\"kind\""))
    }

    @Test
    fun aPanelIsGivenAToolsDataWhereItHasAny() {
        assertEquals(
            """{"model":"a","tokensPerSecond":12.5}""",
            UiPanelPolicy.forPanel(AgentToolResult.text("Model: a", mapOf("model" to "a", "tokensPerSecond" to 12.5))),
        )
        assertEquals(
            """[{"id":"m1","text":"one"}]""",
            UiPanelPolicy.forPanel(AgentToolResult.text("- m1: one", listOf(mapOf("id" to "m1", "text" to "one")))),
        )
        // Text alone stays text, and the panel render_ui shows is not data for a page.
        assertEquals("42", UiPanelPolicy.forPanel(AgentToolResult.text("42")))
        assertEquals("shown", UiPanelPolicy.forPanel(AgentToolResult.text("shown", UiPanel.of("Title", "<p>x</p>"))))
        // An answer stays within what the page may be given at once.
        assertTrue(UiPanelPolicy.MAX_REPLY < UiPanelPolicy.MAX_READ)
    }

    @Test
    fun theFeedIsOneJsonTextInsideWhatThePortCarries() {
        assertEquals("""{"mobiFeed":"{\"engine\":{\"state\":\"ready\"},\"running\":true}"}""", UiPanelPolicy.feed("""{"engine":{"state":"ready"},"running":true}"""))
        // Live enough to be a dashboard, seldom enough to be nothing on the port; and the record says a panel asked.
        assertTrue(UiPanelPolicy.FEED_EVERY_MILLIS in 500L..5_000L)
        assertEquals("subscribe", PanelRecord.describe(UiPanelPolicy.Request.Subscribe))
        assertEquals("unsubscribe", PanelRecord.describe(UiPanelPolicy.Request.Unsubscribe))
    }

    /** The page the panel is shown in, read as the WebView will read it. */
    private val host: String by lazy {
        listOf(File("src/main/assets/agent-ui/host.html"), File("app/src/main/assets/agent-ui/host.html"))
            .firstOrNull { it.isFile }?.readText() ?: error("host.html not found from ${File(".").absolutePath}")
    }

    @Test
    fun theHostPageIsASandboxWithNoNetworkOfItsOwn() {
        // Scripts, and no origin of its own: nothing of the app's is within reach of the page.
        assertTrue(host.contains("""<iframe id="panel" sandbox="allow-scripts" """))
        assertFalse(host.contains("allow-same-origin"))
        assertFalse(host.contains("allow-top-navigation"))
        val policy = Regex("Content-Security-Policy\" content=\"([^\"]+)\"").find(host)!!.groupValues[1]
        for (directive in listOf("default-src 'none'", "connect-src 'none'", "frame-src 'none'", "form-action 'none'", "base-uri 'none'")) {
            assertTrue(directive, policy.contains(directive))
        }
        // Nothing is fetched. Evaluated code is allowed: the agent's probes of its own page need it,
        // and a page that is code already gains nothing by it.
        assertTrue(policy.contains("'unsafe-eval'"))
        assertFalse(policy, policy.contains("http://"))
        assertFalse(policy, policy.contains("https://"))
    }

    @Test
    fun theHostRelaysTheAgentsProbesAndOnlyTheirAnswersGoBack() {
        // The app's probe goes in through the host's own function, into the panel's frame.
        assertTrue(host.contains("window.__mobiInspect = function (request) {"))
        assertTrue(host.contains("frame.contentWindow.postMessage({ mobiInspect: request }, \"*\");"))
        // The page's bridge listens for a probe from its host alone, and answers for itself.
        assertTrue(host.contains("const request = event.data && event.data.mobiInspect;"))
        assertTrue(host.contains("if (request.kind === \"eval\") {"))
        assertTrue(host.contains("answer(true, outline(), null);"))
        // A probe's answer goes back on the port as its own kind, cut to what the app reads.
        assertTrue(host.contains("kind: \"inspected\""))
        assertTrue(host.contains("probed.value.slice(0, 12000)"))
        // The page is never answered as if it had asked something: a probe's answer is not a request.
        assertTrue(host.contains("kind: \"inspected\","))
        assertTrue(host.contains("ok: probed.ok === true,"))
        // A probe that comes before the page is ready is held for it, a few at most, and not lost.
        assertTrue(host.contains("if (!pageReady) { held.push(request); held = held.slice(-8); return true; }"))
        assertTrue(host.contains("if (data.mobiReady === true) {"))
        // The page says when it is ready: once it has been read and its own code has run.
        assertTrue(host.contains("document.addEventListener(\"DOMContentLoaded\", ready); else ready();"))
    }

    @Test
    fun aProbesAnswerIsReadAndNothingElseOfThatKind() {
        assertEquals(
            UiPanelPolicy.Call(7L, UiPanelPolicy.Request.Inspected(ok = true, value = "title: Clock", error = null)),
            UiPanelPolicy.read("""{"kind":"inspected","id":7,"ok":true,"value":"title: Clock"}"""),
        )
        assertEquals(
            UiPanelPolicy.Call(8L, UiPanelPolicy.Request.Inspected(ok = false, value = null, error = "ReferenceError: clock is not defined")),
            UiPanelPolicy.read("""{"kind":"inspected","id":8,"ok":false,"error":"ReferenceError: clock is not defined"}"""),
        )
        // Neither a value nor a reason, or too much of either.
        assertNull(UiPanelPolicy.read("""{"kind":"inspected","id":7,"ok":true}"""))
        assertNull(UiPanelPolicy.read("""{"kind":"inspected","id":7,"ok":false}"""))
        assertNull(UiPanelPolicy.read("""{"kind":"inspected","id":7,"ok":true,"value":"${"x".repeat(UiPanelPolicy.MAX_PROBE + 1)}"}"""))
        assertNull(UiPanelPolicy.read("""{"kind":"inspected","id":7,"ok":false,"error":"${"y".repeat(301)}"}"""))
        // Longer than anything read from the host at once.
        assertNull(UiPanelPolicy.read("""{"kind":"inspected","id":7,"ok":true,"value":"${"x".repeat(UiPanelPolicy.MAX_READ)}"}"""))
    }

    @Test
    fun aProbeIsAnObjectForTheHostWithTheExpressionInsideAString() {
        assertEquals("""{"id":3,"kind":"tree","expression":null}""", UiPanelPolicy.inspect(3, UiPanelPolicy.ProbeKind.TREE, null))
        val expression = "document.querySelector(\"#a\").textContent"
        assertEquals(
            """{"id":4,"kind":"eval","expression":"document.querySelector(\"#a\").textContent"}""",
            UiPanelPolicy.inspect(4, UiPanelPolicy.ProbeKind.EVAL, expression),
        )
        assertEquals(expression, AgentJson.parseObject(UiPanelPolicy.inspect(4, UiPanelPolicy.ProbeKind.EVAL, expression))["expression"])
        // Cut to the most that is run.
        val long = AgentJson.parseObject(UiPanelPolicy.inspect(5, UiPanelPolicy.ProbeKind.EVAL, "x".repeat(9000)))["expression"] as String
        assertEquals(UiPanelPolicy.MAX_EXPRESSION, long.length)
    }

    @Test
    fun theBridgeIsHandedToThePanelAsCodeAndListensOnlyToItsOwn() {
        // The panel is given the bridge by its host, as the text of a function: nothing is loaded for it.
        assertTrue(host.contains("panelBridge.toString()"))
        // The host listens to the panel's frame alone, and the panel to its host alone.
        assertTrue(host.contains("if (event.source !== frame.contentWindow) return;"))
        assertTrue(host.contains("if (event.source !== parent) return;"))
        // A page cannot start a conversation by itself: sending needs a tap.
        assertTrue(host.contains("navigator.userActivation.isActive"))
        assertTrue(host.contains("mobi.send needs a tap"))
        // The same bounds the app checks again are checked once on the way.
        assertTrue(host.contains("payload.text.length <= 2000"))
        assertTrue(host.contains("payload.state.length <= 8192"))
        // A page with a doctype keeps its standards mode: the bridge goes after it.
        assertTrue(host.contains("<!doctype[^>]*>"))
    }

    @Test
    fun theHostTakesThePageFromTheAppAloneAndOnlyOnce() {
        // The app evaluates "window.__mobiPage({...})"; this is what receives it, and it shows a page once.
        assertTrue(host.contains("window.__mobiPage = function (envelope) {"))
        assertTrue(host.contains("typeof envelope.page !== \"string\" || frame.srcdoc) return;"))
        assertTrue(host.contains("frame.srcdoc = withBridge(envelope.page);"))
        // The port carries answers alone: a page does not come down it, and a window message is not listened for.
        assertTrue(host.contains("mobi.onmessage = function (event) {"))
        assertFalse(host.contains("data.page"))
        assertFalse(host.contains("event.source === window"))
    }

    @Test
    fun everyPanelCarriesAStyleKitAndGetsToolDataAsData() {
        // The kit follows the theme; a page's own styles come after it, and a page that wants none of it says so.
        assertTrue(host.contains("const KIT = \"<style>\" +"))
        assertTrue(host.contains("@media (prefers-color-scheme:dark)"))
        assertTrue(host.contains("(/<meta\\s+name=[\"']mobi-kit[\"']\\s+content=[\"']off[\"']/i.test(html) ? \"\" : KIT)"))
        // It goes with the bridge, after a doctype when there is one, so that a page keeps its standards mode.
        assertTrue(host.contains("return doctype ? html.slice(0, doctype[0].length) + prelude + html.slice(doctype[0].length) : prelude + html;"))
        // What a tool keeps as data comes back as data: JSON and only JSON is parsed, and no more than the host reads.
        assertTrue(host.contains("if (reply.error) wait.reject(new Error(reply.error)); else wait.resolve(unpacked(reply.value));"))
        assertTrue(host.contains("if (typeof text !== \"string\" || text.length > 16000 || !/^\\s*[{\\[]/.test(text)) return text;"))
        assertTrue(host.contains("try { return JSON.parse(text); } catch (notJson) { return text; }"))
    }

    @Test
    fun theFeedGoesFromTheAppThroughTheHostToThePageThatAskedForIt() {
        // The app pushes it on the port; the host hands it in unchanged, and answers nothing with it.
        assertTrue(host.contains("if (answer.mobiFeed !== undefined) { frame.contentWindow.postMessage({ mobiFeed: answer.mobiFeed }, \"*\"); return; }"))
        // The page gets it only while it asked, as what it is; what is not JSON is dropped, not thrown.
        assertTrue(host.contains("if (reply.mobiFeed !== undefined) {"))
        assertTrue(host.contains("if (fed) { try { fed(JSON.parse(reply.mobiFeed)); } catch (notJson) { /* not this time */ } }"))
        assertTrue(host.contains("subscribe: (listener) => { fed = typeof listener === \"function\" ? listener : null; return ask(\"subscribe\", {}); },"))
        assertTrue(host.contains("unsubscribe: () => { fed = null; return ask(\"unsubscribe\", {}); },"))
    }
}

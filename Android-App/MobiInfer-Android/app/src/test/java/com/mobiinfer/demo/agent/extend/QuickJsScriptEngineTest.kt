package com.mobiinfer.demo.agent.extend

import com.mobiinfer.demo.agent.AgentJson
import com.mobiinfer.demo.agent.device.Capability
import com.mobiinfer.demo.agent.device.CapabilityRefused
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/** The plugin engine on the desktop build of QuickJS, which the JVM tests load in place of the Android one. */
class QuickJsScriptEngineTest {

    /** Stands in for the app: remembers every call and answers with [answer]. */
    private class App(override val capabilities: Set<Capability> = setOf(Capability.APPS, Capability.FEEDBACK)) : PluginBridge {
        val calls = ArrayList<String>()
        var answer: Any? = "Done on the phone."
        var refuseWith: String? = null

        override suspend fun device(module: String, method: String, args: Map<String, Any?>): Any? {
            calls += "device $module.$method ${AgentJson.write(args)}"
            refuseWith?.let { throw CapabilityRefused(it) }
            return answer
        }

        override suspend fun android(operation: String, args: Map<String, Any?>): Any? {
            calls += "android $operation ${AgentJson.write(args)}"
            // As the real one does: forgetting an object says whether there was one.
            return if (operation == "release") true else answer
        }

        override fun log(text: String) {
            calls += "log $text"
        }

        override fun reset() {
            calls += "reset"
        }
    }

    private val app = App()
    private val engines = ArrayList<QuickJsScriptEngine>()

    private fun engine(app: App = this.app, timeout: Long = 60_000): QuickJsScriptEngine =
        QuickJsScriptEngine(app, timeout).also { engines += it }

    private suspend fun QuickJsScriptEngine.load(code: String): List<ScriptTool> {
        val tools = ArrayList<ScriptTool>()
        load(code) { tools += it }
        return tools
    }

    private fun QuickJsScriptEngine.call(name: String, arguments: String = "{}"): String = runBlocking { call(name, arguments) }

    @Test
    fun aScriptRegistersToolsAndACallRunsThem() = runBlocking {
        val engine = engine()
        val tools = engine.load(
            """
            let notes = [];
            mobi.registerTool({
              name: "word_count",
              description: "Counts the words in a text.",
              parameters: { type: "object", properties: { text: { type: "string" } }, required: ["text"] },
              execute: async (args) => { const text = args.text.trim(); notes.push(text); return String(text.split(/\s+/).length); },
            });
            mobi.registerTool({ name: "notes", description: "Says what came before.", parameters: { type: "object" }, execute: () => notes.join(",") });
            mobi.registerTool({ name: "object", description: "Returns data.", parameters: { type: "object" }, execute: () => ({ a: 1, b: ["x"] }) });
            mobi.registerTool({ name: "nothing", description: "Returns nothing.", parameters: { type: "object" }, execute: () => undefined });
            """.trimIndent(),
        )

        assertEquals(
            listOf("word_count" to "Counts the words in a text.", "notes" to "Says what came before.", "object" to "Returns data.", "nothing" to "Returns nothing."),
            tools.map { it.name to it.description },
        )
        assertEquals(mapOf("type" to "object", "properties" to mapOf("text" to mapOf("type" to "string")), "required" to listOf("text")), AgentJson.parseObject(tools[0].parameters))

        assertEquals("3", engine.call("word_count", """{"text":"  one two   three "}"""))
        assertEquals("2", engine.call("word_count", """{"text":"four five"}"""))
        // The file's own variables live on between calls.
        assertEquals("one two   three,four five", engine.call("notes"))
        assertEquals("""{"a":1,"b":["x"]}""", engine.call("object"))
        assertEquals("", engine.call("nothing"))
    }

    @Test
    fun aToolCanCallThePhoneAndWaitForTheAnswer() = runBlocking {
        val engine = engine()
        engine.load(
            """
            mobi.registerTool({
              name: "open_it", description: "Opens an app.", parameters: { type: "object", properties: { app: { type: "string" } } },
              execute: async (args) => "The app said: " + await mobi.device.intents.open_app({ app: args.app }),
            });
            mobi.registerTool({ name: "device_info", description: "Reads the phone.", parameters: { type: "object" }, execute: () => mobi.device.feedback.device_info() });
            mobi.registerTool({ name: "say", description: "Logs.", parameters: { type: "object" }, execute: () => { console.log("hello", 1, { a: [2] }); return "said"; } });
            """.trimIndent(),
        )

        assertEquals("The app said: Done on the phone.", engine.call("open_it", """{"app":"Clocks"}"""))
        assertEquals("Done on the phone.", engine.call("device_info"))
        // What a script prints is the app's to see, in the order it happened.
        assertEquals("said", engine.call("say"))
        assertEquals(
            listOf("device intents.open_app {\"app\":\"Clocks\"}", "device feedback.device_info {}", """log hello 1 {"a":[2]}"""),
            app.calls,
        )
    }

    @Test
    fun aPluginOnlySeesTheCallsItsCapabilitiesAllow() = runBlocking {
        val engine = engine(App(setOf(Capability.FILES)))
        engine.load(
            """
            mobi.registerTool({ name: "probe", description: "Looks.", parameters: { type: "object" },
              execute: () => [typeof mobi.device.files, typeof mobi.device.intents, typeof mobi.device.messages, typeof mobi.android].join(" ") });
            """.trimIndent(),
        )

        assertEquals("object undefined undefined undefined", engine.call("probe"))
    }

    @Test
    fun whatThePhoneRefusedComesBackAsTheToolsError() = runBlocking {
        val engine = engine()
        engine.load(
            """
            mobi.registerTool({ name: "open_it", description: "Opens an app.", parameters: { type: "object" },
              execute: async () => { await mobi.device.intents.open_app({ app: "Clocks" }); return "opened"; } });
            """.trimIndent(),
        )
        app.refuseWith = "The user did not let the agent use apps."

        val error = assertThrows(IllegalArgumentException::class.java) { engine.call("open_it") }

        assertTrue(error.message, error.message!!.startsWith("The user did not let the agent use apps."))
        assertEquals(1, app.calls.size)
    }

    @Test
    fun aToolThatFailsSaysWhyAndACallToAToolThereIsNotSaysSo() = runBlocking {
        val engine = engine()
        engine.load(
            """
            mobi.registerTool({ name: "pick", description: "Picks.", parameters: { type: "object" },
              execute: (args) => { if (!args.which) throw new Error("Say which one."); return args.which; } });
            """.trimIndent(),
        )

        assertEquals("this", engine.call("pick", """{"which":"this"}"""))
        // Where in the plugin it went wrong, for whoever is writing it.
        assertEquals(
            "Error: Say which one. (line 2 of the plugin)",
            assertThrows(IllegalArgumentException::class.java) { engine.call("pick") }.message,
        )
        assertEquals(
            "Error: The plugin registered no tool named 'missing'.",
            assertThrows(IllegalArgumentException::class.java) { engine.call("missing") }.message,
        )
    }

    @Test
    fun whatTheBridgeAnswersBecomesAPlainObjectNotAMap() = runBlocking {
        val engine = engine()
        app.answer = mapOf("a" to 1L, "b" to listOf("x", 2.5), "c" to mapOf("d" to true))
        engine.load(
            """
            mobi.registerTool({ name: "ask", description: "Asks.", parameters: { type: "object" }, execute: async () => JSON.stringify(await mobi.device.user.ask({})) });
            """.trimIndent(),
        )

        assertEquals("""{"a":1,"b":["x",2.5],"c":{"d":true}}""", engine.call("ask"))
    }

    @Test
    fun androidCallsCrossWithTheirTargetAndArguments() = runBlocking {
        val reflection = App(setOf(Capability.REFLECTION)).apply { answer = 7L }
        val engine = engine(reflection)
        engine.load(
            """
            mobi.registerTool({ name: "reflect", description: "Calls a class.", parameters: { type: "object" }, execute: async () => [
              await mobi.android.call("java.lang.Math", "max", [3, 7]),
              await mobi.android.construct("java.lang.StringBuilder", ["a"]),
              await mobi.android.call(5, "append", ["b"]),
              await mobi.android.call(5, "length", []),
              await mobi.android.field(5, "count"),
              await mobi.android.release(5),
            ].join("|") });
            """.trimIndent(),
        )

        assertEquals("7|7|7|7|7|true", engine.call("reflect"))
        assertEquals(
            listOf(
                """android call_static {"class":"java.lang.Math","method":"max","args":[3,7]}""",
                """android construct {"class":"java.lang.StringBuilder","args":["a"]}""",
                """android call {"handle":5,"method":"append","args":["b"]}""",
                """android call {"handle":5,"method":"length","args":[]}""",
                """android field {"handle":5,"name":"count"}""",
                "android release {\"handle\":5}",
            ),
            reflection.calls,
        )
    }

    @Test
    fun aRegistrationThatIsNotAToolFailsTheLoadWithTheReason() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            runBlocking { engine().load("""mobi.registerTool({ name: "x" });""") }
        }

        assertEquals("registerTool: \"description\" is missing or not a string", error.message)
        // Whatever is passed, the script hands over an object; its fields are what is checked.
        assertEquals(
            "registerTool: \"name\" is missing or not a string",
            assertThrows(IllegalArgumentException::class.java) { runBlocking { engine().load("mobi.registerTool(1);") } }.message,
        )
    }

    @Test
    fun aBrokenScriptFailsWithItsLine() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            runBlocking { engine().load("mobi.registerTool({") }
        }

        assertTrue(error.message, error.message!!.startsWith("SyntaxError"))
        val thrown = assertThrows(IllegalArgumentException::class.java) {
            runBlocking { engine().load("throw new Error(\"set up wrong\")") }
        }
        assertEquals("main.js, line 1: Error: set up wrong", thrown.message)
    }

    @Test
    fun scriptBusyTooLongIsStoppedAndTheEngineStillWorks() = runBlocking {
        val engine = engine()
        engine.load(
            """
            mobi.registerTool({ name: "spin", description: "Never ends.", parameters: { type: "object" }, execute: () => { while (true) {} } });
            mobi.registerTool({ name: "fine", description: "Ends.", parameters: { type: "object" }, execute: () => "fine" });
            """.trimIndent(),
        )

        val started = System.nanoTime()
        val error = assertThrows(IllegalArgumentException::class.java) { engine.call("spin") }
        val seconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started)

        assertTrue(error.message, error.message!!.startsWith("The tool \"spin\" ran too long and was stopped."))
        assertTrue("stopped in $seconds s", seconds in 3..20)
        // The engine is as good as before.
        assertEquals("fine", engine.call("fine"))
    }

    @Test
    fun aCallThatWaitsTooLongIsAnErrorNotTheRunsEnd() = runBlocking {
        val engine = engine(timeout = 300)
        engine.load(
            """
            mobi.registerTool({ name: "slow", description: "Waits.", parameters: { type: "object" }, execute: async () => { await mobi.wait(5000); return "late"; } });
            """.trimIndent(),
        )

        val error = assertThrows(IllegalArgumentException::class.java) { engine.call("slow") }

        assertTrue(error.message, error.message!!.startsWith("The tool \"slow\" ran too long and was stopped."))
    }

    @Test
    fun stoppingTheCallerStopsBusyScriptAtOnce() = runBlocking {
        val engine = engine()
        engine.load(
            """
            mobi.registerTool({ name: "spin", description: "Never ends.", parameters: { type: "object" }, execute: () => { while (true) {} } });
            """.trimIndent(),
        )

        // The engine's own call, not the runBlocking wrapper this test class uses elsewhere.
        val call = async(Dispatchers.Default) { engine.call("spin", "{}") }
        delay(300)
        call.cancel()

        withTimeout(TimeUnit.SECONDS.toMillis(5)) { call.join() }
        assertTrue(call.isCancelled)
    }

    @Test
    fun aClosedEngineReportsItselfAsAnError() = runBlocking {
        val engine = engine()
        engine.load("""mobi.registerTool({ name: "x", description: "d", parameters: { type: "object" }, execute: () => "x" });""")
        engine.close()

        // An IllegalArgumentException, not a cancellation of the run.
        assertThrows(IllegalArgumentException::class.java) { engine.call("x") }
        Unit
    }

    @Test
    fun aScriptCannotReadFilesOrReachTheNetwork() = runBlocking {
        val engine = engine()
        engine.load(
            """
            mobi.registerTool({ name: "probe", description: "Looks.", parameters: { type: "object" }, execute: () => [
              typeof std, typeof os, typeof require, typeof fetch, typeof XMLHttpRequest, typeof JavaBridge,
            ].join(" ") });
            """.trimIndent(),
        )

        assertEquals("undefined undefined undefined undefined undefined undefined", engine.call("probe"))
    }

    @Test
    fun twoPluginsKeepSeparateState() = runBlocking {
        val first = engine()
        val second = engine()
        val code = """
            let count = 0;
            mobi.registerTool({ name: "next", description: "Counts.", parameters: { type: "object" }, execute: () => String(++count) });
            """.trimIndent()
        first.load(code)
        second.load(code)

        assertEquals("1", first.call("next"))
        assertEquals("1", second.call("next"))
        assertEquals("2", first.call("next"))
        assertEquals("2", second.call("next"))
    }

    @Test
    fun variablesOfOnePluginStayOutOfTheGlobalScope() = runBlocking {
        val engine = engine()
        engine.load(
            """
            var secret = 7; const also = 1;
            mobi.registerTool({ name: "read", description: "Reads.", parameters: { type: "object" }, execute: () => secret + also });
            """.trimIndent(),
        )
        // Another load of the same file would clash if these were globals.
        engine.load("var secret = 7; const also = 1;")

        assertEquals("8", engine.call("read"))
    }

    @Test
    fun aScriptOutOfMemoryIsStoppedNotTheApp() = runBlocking {
        val engine = engine()
        val error = assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                engine().load(
                    """mobi.registerTool({ name: "big", description: "Eats memory.", parameters: { type: "object" }, execute: () => "x" });
                       let a = []; while (true) a.push(new Array(100000).fill(1));""",
                )
            }
        }

        assertTrue(error.message, !error.message.isNullOrBlank())
        assertEquals(0, app.calls.size)
    }
}

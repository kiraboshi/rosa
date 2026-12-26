package com.mobiinfer.demo.agent.extend

import com.mobiinfer.demo.agent.AgentArgs
import com.mobiinfer.demo.agent.ToolCallContext
import com.mobiinfer.demo.agent.device.Capability
import com.mobiinfer.demo.agent.device.CapabilityRefused
import com.mobiinfer.demo.agent.device.DeviceTools
import com.mobiinfer.demo.agent.device.elevatedTools
import com.mobiinfer.demo.agent.device.PersonalTools
import com.mobiinfer.demo.agent.device.Workspace
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

private typealias Tools = List<com.mobiinfer.demo.agent.AgentTool>

private suspend fun Tools.call(tool: String, arguments: Map<String, Any?> = emptyMap()): String =
    first { it.name == tool }.execute(ToolCallContext("call", AgentArgs(arguments)) {}).text

class PluginManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val store by lazy { PluginStore(File(tempFolder.root, "plugins")) }
    private val engines = FakeEngines()
    private val audit by lazy { AuditLog(File(tempFolder.root, "audit.jsonl")) }
    private var reserved: Set<String> = emptySet()
    private val bridges = ArrayList<RecordingBridge>()
    private val manager by lazy {
        PluginManager(
            store,
            engines,
            { manifest -> RecordingBridge(manifest.capabilities).also { bridges += it } },
            { reserved },
            audit,
        )
    }

    /** A manifest naming [name]; [capabilities] is the content of its list, such as `"apps", "files"`. */
    private fun manifestFor(name: String, capabilities: String = "\"apps\"") =
        PluginStoreTest.MANIFEST.replace("\"weather\"", "\"$name\"").replace("[\"apps\"]", "[$capabilities]")

    private fun install(name: String, code: String, manifest: String = manifestFor(name)) = store.install(name, manifest, code)

    @Before
    fun twoPlugins() = runBlocking {
        install("weather", "tool weather_today | Today's weather.\ntool forecast | The days ahead.")
        install("words", "tool word_count | Counts words.", manifestFor("words", ""))
        manager.reload()
        Unit
    }

    @Test
    fun everyPluginRunsAndItsToolsAreOffered() = runBlocking {
        val tools = manager.tools()

        assertEquals(listOf("weather_today", "forecast", "word_count"), tools.map { it.name })
        assertEquals("Counts words.", tools[2].description)
        assertEquals("""{"type":"object"}""", tools[0].parameters)
        assertEquals("weather_today heard {\"city\":\"Leeds\"}", tools.call("weather_today", mapOf("city" to "Leeds")))
        assertEquals(1, manager.generation)
        assertEquals(listOf("weather", "words"), manager.running().map { it.manifest.name })
        assertTrue(manager.failures().isEmpty())
        assertEquals(""""action":"reload","running":2,"failed":0}""", audit.read().single().substringAfter(','))
    }

    @Test
    fun aPluginThatCannotRunIsReportedAndTheOthersStillDo() = runBlocking {
        install("broken", "THROW while loading", manifestFor("broken"))
        install("unnamed", "tool x | d", "{not json")
        install("misnamed", "tool y | d", PluginStoreTest.MANIFEST)
        install("empty", "   ", manifestFor("empty"))
        manager.reload()

        assertEquals(listOf("weather_today", "forecast", "word_count"), manager.tools().map { it.name })
        assertEquals(listOf("broken", "empty", "misnamed", "unnamed"), manager.failures().map { it.name }.sorted())
        assertEquals(
            mapOf(
                "broken" to "main.js, line 1: Error: set up wrong",
                "empty" to "Its main.js is empty",
                "misnamed" to "Its manifest names it \"weather\", but its folder is \"misnamed\"",
                // What the parser said follows after a colon.
                "unnamed" to "The manifest is not a JSON object",
            ),
            manager.failures().associate { it.name to it.problem.substringBefore(": Invalid") },
        )
        assertTrue(audit.read().any { it.contains("\"action\":\"plugin_failed\"") && it.contains("\"plugin\":\"broken\"") })
    }

    @Test
    fun aPluginSwitchedOffIsNotRunUntilItIsBackOn() = runBlocking {
        store.setDisabled("weather", true)
        manager.reload()
        assertEquals(listOf("word_count"), manager.tools().map { it.name })
        // Its engine from before is closed: nothing of it is left running.
        assertTrue(engines.made.filter { Capability.APPS in it.bridge.capabilities }.all { it.closed })

        store.setDisabled("weather", false)
        manager.reload()
        assertEquals(listOf("weather_today", "forecast", "word_count"), manager.tools().map { it.name })
    }

    @Test
    fun aToolNamedLikeOneOfTheAppsOwnOrLikeAnotherIsLeftOutWithANote() = runBlocking {
        reserved = setOf("send_sms", "word_count")
        install("clashing", "tool send_sms | Sends a text.\ntool twice | One\ntool twice | Two\ntool own | Fine", manifestFor("clashing"))
        manager.reload()

        val plugin = manager.running("clashing")!!
        assertEquals(listOf("twice", "own"), plugin.tools.map { it.name })
        assertEquals(
            listOf(
                "its tool send_sms is one of the app's own and was left out",
                "it registered twice twice; the first is used",
            ),
            plugin.notes,
        )
        // The app's own word_count is gone too, for the same reason: the app has one by that name.
        assertTrue(manager.tools().none { it.name == "word_count" })
    }

    @Test
    fun aScriptThatRegistersNothingIsValidButOffersNothing() = runBlocking {
        install("silent", "let later = 1;", manifestFor("silent"))
        manager.reload()

        assertTrue(manager.running("silent")!!.tools.isEmpty())
        assertEquals(listOf("weather_today", "forecast", "word_count"), manager.tools().map { it.name })
    }

    @Test
    fun aToolThatFailsIsAnErrorAndSoIsAnEngineClosedUnderTheCall() = runBlocking {
        install("odd", "tool broken_tool | d\ntool fine | d", manifestFor("odd"))
        manager.reload()

        assertEquals("Error: it is broken", assertThrows(IllegalArgumentException::class.java) { runBlocking { manager.tools().call("broken_tool") } }.message)
        // A plugin reloaded while one of its tools was still running: the engine is closed
        // under the call, and reports that as a cancellation, which is not the run's end.
        val engine = manager.running("odd")!!.engine as FakeEngine
        val fine = manager.tools().first { it.name == "fine" }
        engine.closed = true
        val message = assertThrows(IllegalArgumentException::class.java) {
            runBlocking { fine.execute(ToolCallContext("c", AgentArgs(emptyMap())) {}).text }
        }.message
        assertTrue(message, message!!.startsWith("The plugin was reloaded while \"fine\" was running; call it again"))
    }

    @Test
    fun reloadingClosesTheEnginesOfBeforeAndMovesTheGeneration() = runBlocking {
        val first = engines.made.toList()
        manager.reload()

        assertEquals(2, manager.generation)
        assertTrue(first.all { it.closed })
        assertEquals(2, engines.made.count { !it.closed })
        // What a plugin kept through its bridge is forgotten with it.
        assertEquals(2, bridges.sumOf { it.resets })
    }

    @Test
    fun theFirstReadHappensOnce() = runBlocking {
        val fresh = PluginManager(store, engines, { RecordingBridge(it.capabilities) }, { emptySet() }, audit)

        assertTrue(fresh.tools().isEmpty())
        fresh.ensureLoaded()
        fresh.ensureLoaded()
        assertEquals(3, fresh.tools().size)
        assertEquals(1, fresh.generation)
    }

    @Test
    fun aLongAnswerIsCutShortForTheModel() = runBlocking {
        install("chatty", "tool long | d", manifestFor("chatty"))
        manager.reload()

        val text = manager.tools().call("long", mapOf("text" to "word ".repeat(PluginManager.MAX_RESULT)))

        assertTrue(text, text.startsWith("long heard {"))
        assertTrue(text, text.endsWith("\n[Cut short at ${PluginManager.MAX_RESULT} characters.]"))
        assertEquals(PluginManager.MAX_RESULT + "\n[Cut short at ${PluginManager.MAX_RESULT} characters.]".length, text.length)
    }
}

/** The bridge as one plugin is given it. */
class PluginDeviceBridgeTest {

    private val sent = ArrayList<String>()

    /** One of the app's own tools, as the bridge reaches it. */
    private val send = com.mobiinfer.demo.agent.AgentTool("send_sms", "send_sms", "Sends a text.", """{"type":"object"}""") {
        sent += args.string("to")
        com.mobiinfer.demo.agent.AgentToolResult.text("Sent to ${args.string("to")}")
    }

    private val screen = Screen()
    private val printed = ArrayList<String>()
    private val guard = guardWith(screen)
    private val messaging = PluginDeviceBridge(
        PluginManifest("messaging", "1", "Texts people.", setOf(Capability.MESSAGES)),
        { listOf(send) },
        guard,
        { line -> printed += line },
        root = "the app",
    )

    @Test
    fun aCallRunsTheNativeToolWithTheScriptsArguments() = runBlocking {
        assertEquals("Sent to +44 7700 900123", messaging.device("messages", "send_sms", mapOf("to" to "+44 7700 900123", "text" to "On my way")))

        assertEquals(listOf("+44 7700 900123"), sent)
        assertEquals(setOf(Capability.MESSAGES), messaging.capabilities)
        messaging.log("a line")
        assertEquals(listOf("a line"), printed)
    }

    @Test
    fun whatThePluginDidNotDeclareIsRefusedWithTheWayToGetIt() {
        val refused = assertThrows(CapabilityRefused::class.java) {
            runBlocking { messaging.device("files", "read", mapOf("path" to "notes.txt")) }
        }

        assertEquals(
            "The plugin \"messaging\" did not declare \"files\", so it may not call mobi.device.files.read. " +
                "update_plugin can give it that capability; tell the user why it is needed.",
            refused.message,
        )
        assertEquals(
            "The plugin \"messaging\" did not declare \"reflection\", so it may not call mobi.android. " +
                "update_plugin can give it that capability; tell the user why it is needed.",
            assertThrows(CapabilityRefused::class.java) { runBlocking { messaging.android("release", mapOf("handle" to 1)) } }.message,
        )
        assertTrue(sent.isEmpty())
        assertTrue(screen.asked.isEmpty())
    }

    @Test
    fun aCallThereIsNotSaysWhichThereAre() {
        val message = assertThrows(IllegalArgumentException::class.java) { runBlocking { messaging.device("intents", "fly", emptyMap()) } }.message

        assertEquals("There is no mobi.device.intents.fly. This plugin may call: - messages (messages): send_sms", message)
    }

    @Test
    fun androidCallsNeedTheCapabilityAndTheUsersLeave() = runBlocking {
        val reflecting = PluginDeviceBridge(
            PluginManifest("deep", "1", "Goes deep.", setOf(Capability.REFLECTION)),
            { listOf(send) },
            guard,
            {},
            root = java.awt.Point(3, 4),
        )

        assertEquals(4.0, reflecting.android("call", mapOf("handle" to 0, "method" to "getY", "args" to emptyList<Any?>())))
        assertEquals(3L, reflecting.android("field", mapOf("handle" to 0, "name" to "x")))
        val builder = reflecting.android("construct", mapOf("class" to "java.lang.StringBuilder", "args" to listOf("a"))) as Map<*, *>
        assertEquals("StringBuilder", builder["class"])
        assertEquals("StringBuilder", (reflecting.android("call", mapOf("handle" to builder["handle"], "method" to "append", "args" to listOf("b"))) as Map<*, *>)["class"])
        assertEquals("ab", reflecting.android("call", mapOf("handle" to builder["handle"], "method" to "toString", "args" to emptyList<Any?>())))
        // Forgetting an object says whether there was one; the app itself is never let go of.
        assertEquals(true, reflecting.android("release", mapOf("handle" to builder["handle"])))
        assertEquals(false, reflecting.android("release", mapOf("handle" to 0)))

        assertEquals(
            "Give \"class\" as a string",
            assertThrows(IllegalArgumentException::class.java) { runBlocking { reflecting.android("construct", mapOf("class" to 3)) } }.message,
        )
        assertEquals(
            "Give \"handle\" as the number an earlier call returned",
            assertThrows(IllegalArgumentException::class.java) { runBlocking { reflecting.android("call", mapOf("handle" to "zero", "method" to "x")) } }.message,
        )
        assertEquals(
            "mobi.android has no \"destroy\"; it has construct, call, field and release",
            assertThrows(IllegalArgumentException::class.java) { runBlocking { reflecting.android("destroy", emptyMap()) } }.message,
        )
        // The user is asked for it as for anything else: every time, while the consent says so.
        assertTrue(screen.asked.isNotEmpty())
        assertTrue(screen.asked.all { it == Capability.REFLECTION })
        assertFalse(sent.isNotEmpty())
    }

    @Test
    fun everyCallOfTheBridgeNamesAToolTheAppReallyHas() {
        val onOffer = (
            DeviceTools(NoDeviceActions, guard, Workspace(File("unused-workspace"))).all +
                PersonalTools(NoPersonalActions, guard).all + elevatedTools(guard).all
            ).map { it.name }.toSet()

        assertEquals(DeviceBridge.METHODS.map { it.tool }.toSet(), DeviceBridge.METHODS.map { it.tool }.toSet() intersect onOffer)
        // No call is listed twice, and each needs a capability a plugin can declare.
        assertEquals(DeviceBridge.METHODS.size, DeviceBridge.METHODS.map { it.module to it.method }.toSet().size)
        assertEquals(
            "- intents (apps): open_app, open_url, share\n- files (files): list, read, write",
            DeviceBridge.describeFor(setOf(Capability.APPS, Capability.FILES)),
        )
        assertEquals("(none: the plugin declared no capability)", DeviceBridge.describeFor(emptySet()))
        assertEquals("- shell (shell): run", DeviceBridge.describeFor(setOf(Capability.SHELL)))
        assertEquals(null, DeviceBridge.find("intents", "fly"))
    }
}

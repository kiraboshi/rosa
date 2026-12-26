package com.mobiinfer.demo.agent.extend

import com.mobiinfer.demo.agent.AgentArgs
import com.mobiinfer.demo.agent.Skill
import com.mobiinfer.demo.agent.ToolCallContext
import com.mobiinfer.demo.agent.ToolExecutionMode
import com.mobiinfer.demo.agent.SystemPromptBuilder
import com.mobiinfer.demo.agent.device.Capability
import com.mobiinfer.demo.agent.device.CapabilityGuard
import com.mobiinfer.demo.agent.device.CapabilityRefused
import com.mobiinfer.demo.agent.device.Consent
import com.mobiinfer.demo.agent.device.ConsentStore
import com.mobiinfer.demo.agent.device.FakePreferences
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ExtensionToolsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val consent = ConsentStore(FakePreferences())
    private val engines = FakeEngines()
    private val audit by lazy { AuditLog(File(tempFolder.root, "agent/audit.jsonl")) }
    private val store by lazy { PluginStore(File(tempFolder.root, "agent/plugins")) }
    private val skills by lazy { SkillStore(File(tempFolder.root, "agent/skills")) }
    private val instructions by lazy { AgentInstructions(File(tempFolder.root, "agent/AGENTS.md")) }

    /** The agent's own prompt: the file the tools keep beside the instructions. */
    private val prompt by lazy { AgentPrompt(File(tempFolder.root, "agent/${AgentPrompt.FILE_NAME}")) { 1_700_000_000_000L } }
    private lateinit var screen: Screen
    private lateinit var manager: PluginManager
    private lateinit var tools: ExtensionTools

    private val weatherCode = "tool weather_today | Today's weather."

    @Before
    fun build() {
        build(Screen())
    }

    /** The tools, with the user played by [who]: null is nobody there to ask. */
    private fun build(who: Screen?, saved: List<String> = emptyList()) {
        val guard = CapabilityGuard(consent, { true }, who)
        screen = who ?: Screen()
        manager = PluginManager(store, engines, { RecordingBridge(it.capabilities) }, { setOf("send_sms") }, audit) { 1_700_000_000_000L }
        tools = ExtensionTools(skills, manager, store, instructions, ExtensionGate(guard), audit, PLAIN_TEXTS, secretNames = { saved }) { 1_700_000_000_000L }
    }

    private fun tool(name: String) = tools.all.first { it.name == name }

    private fun call(name: String, vararg args: Pair<String, Any?>): String =
        runBlocking { tool(name).execute(ToolCallContext("c", AgentArgs(args.toMap())) {}).text }

    private fun createWeather() {
        call("create_plugin", "name" to "weather", "description" to "Today's weather.", "capabilities" to listOf("apps"), "source" to weatherCode)
        screen.approvals.clear()
    }

    @Test
    fun everyToolIsWellFormedAndTheOnesThatChangeSomethingGoOneAtATime() {
        assertEquals(
            listOf(
                "list_plugins", "create_plugin", "update_plugin", "disable_plugin", "undo_plugin",
                "load_skill", "create_skill", "delete_skill", "write_instructions",
            ),
            tools.all.map { it.name },
        )
        for (tool in tools.all) {
            assertEquals(tool.name, false, tool.schema["additionalProperties"])
            assertEquals(tool.name, "object", tool.schema["type"])
            assertTrue(tool.name, tool.description.isNotBlank())
        }
        for (name in listOf("list_plugins", "load_skill")) assertEquals(name, ToolExecutionMode.PARALLEL, tool(name).executionMode)
        for (name in tools.all.map { it.name } - listOf("list_plugins", "load_skill")) {
            assertEquals(name, ToolExecutionMode.SEQUENTIAL, tool(name).executionMode)
        }
    }

    @Test
    fun aPluginIsInstalledOnlyWithTheUsersYesAndIsLiveFromThen() {
        assertEquals(
            "Plugin \"weather\" is installed. Its tools are there from your next step: weather_today.",
            call("create_plugin", "name" to "weather", "description" to "Today's weather.", "capabilities" to listOf("apps"), "source" to weatherCode),
        )

        assertEquals(PluginStoreTest.MANIFEST, store.read("weather")!!.manifest)
        assertEquals(listOf("weather_today"), manager.tools().map { it.name })
        // What was shown before anything was written: what it is, what it may touch, and its code.
        assertEquals(
            Triple(
                "Install plugin \"weather\"?",
                listOf("Version" to "1.0", "What it does" to "Today's weather.", "Capabilities" to "apps", "Source" to "${weatherCode.length} characters"),
                weatherCode,
            ),
            screen.approvals.single(),
        )
        assertEquals(
            """{"time":1700000000000,"action":"install_plugin","plugin":"weather","version":"1.0","capabilities":["apps"]}""",
            audit.read().last { it.contains("install_plugin") },
        )
    }

    @Test
    fun aPluginWithSecretsIsShownWithThemAndToldWhenOneIsNotSaved() {
        build(Screen(), saved = listOf("brave"))
        val code = "tool ask | Asks a service."

        assertEquals(
            "Plugin \"asker\" is installed. Its tools are there from your next step: ask. " +
                "There is no secret named \"deepseek\" saved yet, so its requests with it will fail until the user saves it in Settings, under Secrets for plugins.",
            call(
                "create_plugin", "name" to "asker", "description" to "Asks a service.", "capabilities" to listOf("http"),
                "secrets" to listOf("Brave", "deepseek", "brave"), "source" to code,
            ),
        )

        // What the user saw: the secrets named after the capabilities. There is no value to show: the agent has none either.
        assertEquals(
            listOf("Version" to "1.0", "What it does" to "Asks a service.", "Capabilities" to "http", "Secrets it may use" to "brave, deepseek", "Source" to "${code.length} characters"),
            screen.approvals.single().second,
        )
        assertEquals(
            """{"time":1700000000000,"action":"install_plugin","plugin":"asker","version":"1.0","capabilities":["http"],"secrets":["brave","deepseek"]}""",
            audit.read().last { it.contains("install_plugin") },
        )
        assertTrue(store.read("asker")!!.manifest, store.read("asker")!!.manifest.contains(""""secrets":["brave","deepseek"]"""))
        assertTrue(call("list_plugins"), call("list_plugins").endsWith("  Secrets: brave, deepseek"))

        // Changing them is a change the user sees too; with every secret saved, nothing more is said.
        screen.approvals.clear()
        assertEquals("Plugin \"asker\" is changed. Its tools are there from your next step: ask.", call("update_plugin", "name" to "asker", "secrets" to listOf("brave")))
        assertEquals(
            listOf("What it does" to "Asks a service.", "Capabilities" to "http", "Secrets it may use" to "brave", "Source" to "${code.length} characters"),
            screen.approvals.single().second,
        )
        assertFalse(store.read("asker")!!.manifest, store.read("asker")!!.manifest.contains("deepseek"))
    }

    @Test
    fun aPluginWithSecretsAndNoWayToUseThemIsRefusedBeforeTheUserSeesAnything() {
        val refused = assertThrows(IllegalArgumentException::class.java) {
            call(
                "create_plugin", "name" to "asker", "description" to "Asks.", "capabilities" to emptyList<String>(),
                "secrets" to listOf("brave"), "source" to weatherCode,
            )
        }

        assertEquals("A plugin with secrets needs the \"http\" capability, since a request header is the only place it can use one", refused.message)
        assertTrue(screen.approvals.isEmpty())
    }

    @Test
    fun whenTheUserSaysNoNothingIsWritten() {
        screen.approves = false

        val refused = assertThrows(CapabilityRefused::class.java) {
            call("create_plugin", "name" to "weather", "description" to "Today's weather.", "capabilities" to listOf("apps"), "source" to weatherCode)
        }

        assertEquals(ExtensionGate.DECLINED, refused.message)
        assertTrue(store.names().isEmpty())
        assertTrue(manager.tools().isEmpty())
        assertTrue(audit.read().none { it.contains("install_plugin") })
    }

    @Test
    fun withNobodyThereToAskNothingIsChanged() {
        build(null)

        val refused = assertThrows(CapabilityRefused::class.java) {
            call("create_plugin", "name" to "weather", "description" to "Today's weather.", "capabilities" to listOf("apps"), "source" to weatherCode)
        }

        assertEquals(ExtensionGate.NOBODY, refused.message)
        assertTrue(store.names().isEmpty())
    }

    @Test
    fun allowedForGoodMeansNoQuestionAndSwitchedOffMeansNothingMoves() {
        consent.set(Capability.PLUGINS, Consent.ALLOW)
        call("create_plugin", "name" to "weather", "description" to "Today's weather.", "capabilities" to listOf("apps"), "source" to weatherCode)
        call("create_skill", "name" to "pdf-forms", "description" to "Filling in PDF forms.", "content" to "# PDF forms\n\nFill them.")
        call("write_instructions", "text" to "Always answer in Welsh.")

        assertTrue(screen.approvals.isEmpty())
        assertEquals(listOf("weather"), store.names())
        assertEquals("Always answer in Welsh.", instructions.read()!!.content)

        consent.set(Capability.PLUGINS, Consent.DENY)
        val changes = listOf(
            "create_plugin" to arrayOf<Pair<String, Any?>>("name" to "news", "description" to "d", "capabilities" to emptyList<String>(), "source" to weatherCode),
            "update_plugin" to arrayOf<Pair<String, Any?>>("name" to "weather", "description" to "d"),
            "disable_plugin" to arrayOf<Pair<String, Any?>>("name" to "weather", "disabled" to false),
            "undo_plugin" to arrayOf<Pair<String, Any?>>("name" to "weather"),
            "create_skill" to arrayOf<Pair<String, Any?>>("name" to "other", "description" to "d", "content" to "c"),
            "delete_skill" to arrayOf<Pair<String, Any?>>("name" to "pdf-forms"),
            "write_instructions" to arrayOf<Pair<String, Any?>>("text" to "x"),
        )
        for ((name, arguments) in changes) {
            assertEquals(name, ExtensionGate.OFF, assertThrows(name, CapabilityRefused::class.java) { call(name, *arguments) }.message)
        }
        assertEquals("Always answer in Welsh.", instructions.read()!!.content)
        // Reading is not changing.
        assertTrue(call("list_plugins").startsWith("Plugins:"))
        assertEquals("# pdf-forms\n\n# PDF forms\n\nFill them.", call("load_skill", "name" to "pdf-forms"))
        assertEquals(listOf("weather"), store.names())
    }

    @Test
    fun whatIsWrongIsSaidBeforeTheUserIsAsked() {
        for ((args, start) in listOf(
            listOf("name" to "Weather", "description" to "d", "capabilities" to emptyList<String>(), "source" to weatherCode) to "Plugin names",
            listOf("name" to "mobi", "description" to "d", "capabilities" to emptyList<String>(), "source" to weatherCode) to "\"mobi\" is a name the app keeps for itself",
            listOf("name" to "weather", "description" to "d", "capabilities" to listOf("rocket"), "source" to weatherCode) to "Unknown capabilities: rocket",
            listOf("name" to "weather", "description" to "", "capabilities" to emptyList<String>(), "source" to weatherCode) to "Give the plugin a description",
            listOf("name" to "weather", "description" to "d", "capabilities" to emptyList<String>(), "source" to "  ") to "The plugin needs its JavaScript",
            listOf("name" to "weather", "description" to "d", "capabilities" to "apps", "source" to weatherCode) to "Argument \"capabilities\" must be a list of strings",
        )) {
            val message = assertThrows(IllegalArgumentException::class.java) { call("create_plugin", *args.toTypedArray()) }.message
            assertTrue(message, message!!.startsWith(start))
        }
        createWeather()
        assertEquals(
            "There is a plugin named \"weather\" already; use update_plugin, or give this one another name",
            assertThrows(IllegalArgumentException::class.java) {
                call("create_plugin", "name" to "weather", "description" to "d", "capabilities" to emptyList<String>(), "source" to weatherCode)
            }.message,
        )
        assertTrue(screen.approvals.isEmpty())
    }

    @Test
    fun aPluginIsChangedInCodeOrInWhatItDeclares() {
        createWeather()

        assertEquals(
            "Plugin \"weather\" is changed. Its tools are there from your next step: weather_today, forecast.",
            call("update_plugin", "name" to "weather", "source" to "$weatherCode\ntool forecast | The days ahead."),
        )
        assertEquals(listOf(weatherCode), File(tempFolder.root, "agent/plugins/weather/versions").listFiles()!!.map { it.readText() })
        val longer = "$weatherCode\ntool forecast | The days ahead."
        assertEquals(
            listOf("What it does" to "Today's weather.", "Capabilities" to "apps", "Source" to "${longer.length} characters (was ${weatherCode.length} characters)"),
            screen.approvals.last().second,
        )

        // Only what it may touch changes; its code is left as it is.
        screen.approvals.clear()
        call("update_plugin", "name" to "weather", "capabilities" to listOf("apps", "files"), "description" to "Today's weather, anywhere.")
        assertEquals(
            PluginStoreTest.MANIFEST.replace("\"apps\"]", "\"apps\",\"files\"]").replace("Today's weather.", "Today's weather, anywhere."),
            store.read("weather")!!.manifest,
        )
        assertEquals(
            listOf("What it does" to "Today's weather, anywhere.", "Capabilities" to "apps, files", "Source" to "${longer.length} characters"),
            screen.approvals.single().second,
        )
        assertEquals(
            """{"time":1700000000000,"action":"update_plugin","plugin":"weather","version":"1.0","capabilities":["apps","files"]}""",
            audit.read().last { it.contains("update_plugin") },
        )

        assertEquals("That is what the plugin already has", assertThrows(IllegalArgumentException::class.java) { call("update_plugin", "name" to "weather", "source" to "$weatherCode\ntool forecast | The days ahead.") }.message)
        assertEquals("Say what to change: source, capabilities, secrets or description", assertThrows(IllegalArgumentException::class.java) { call("update_plugin", "name" to "weather") }.message)
        assertEquals(
            "There is no plugin named \"news\"; list_plugins shows the ones there are",
            assertThrows(IllegalArgumentException::class.java) { call("update_plugin", "name" to "news", "description" to "d") }.message,
        )
    }

    @Test
    fun aBrokenManifestIsMendedByGivingBothOfItsLines() {
        createWeather()
        store.writeManifest("weather", "{oops")

        assertEquals(
            "The plugin's manifest is broken, so give both its description and its capabilities",
            assertThrows(IllegalArgumentException::class.java) { call("update_plugin", "name" to "weather", "source" to weatherCode) }.message,
        )
        call("update_plugin", "name" to "weather", "description" to "Mended.", "capabilities" to listOf("apps"))
        assertEquals(PluginStoreTest.MANIFEST.replace("Today's weather.", "Mended."), store.read("weather")!!.manifest)
    }

    @Test
    fun aPluginIsSwitchedOffAndOnAndPutBack() {
        createWeather()

        // Switching off is the safe way: nobody is asked.
        assertEquals("Plugin \"weather\" is switched off. Its tools are gone from your next step.", call("disable_plugin", "name" to "weather"))
        assertTrue(manager.tools().isEmpty())
        assertTrue(screen.approvals.isEmpty())
        assertEquals("Plugin \"weather\" is already off.", call("disable_plugin", "name" to "weather"))
        assertTrue(call("list_plugins").endsWith("Switched off: weather\n".trim()))

        // Switching on runs its code again: that is shown.
        assertEquals("Plugin \"weather\" is changed. Its tools are there from your next step: weather_today.", call("disable_plugin", "name" to "weather", "disabled" to false))
        assertEquals("Switch plugin \"weather\" back on?", screen.approvals.single().first)
        assertEquals(listOf("weather_today"), manager.tools().map { it.name })
        assertEquals("Plugin \"weather\" is already on.", call("disable_plugin", "name" to "weather", "disabled" to false))
        assertEquals(
            "There is no plugin named \"news\"; list_plugins shows the ones there are",
            assertThrows(IllegalArgumentException::class.java) { call("disable_plugin", "name" to "news") }.message,
        )

        // Back to the code before the last change, and forward again; neither asks.
        call("update_plugin", "name" to "weather", "source" to "$weatherCode\ntool forecast | The days ahead.")
        screen.approvals.clear()
        assertEquals("Plugin \"weather\" is back to its earlier code. Its tools are there from your next step: weather_today.", call("undo_plugin", "name" to "weather"))
        assertEquals("Plugin \"weather\" is back to its earlier code. Its tools are there from your next step: weather_today, forecast.", call("undo_plugin", "name" to "weather"))
        assertTrue(screen.approvals.isEmpty())
        assertEquals("Plugin \"news\" has no earlier code to go back to.", call("undo_plugin", "name" to "news"))

        // Put back while it is switched off: saved, and said so.
        call("disable_plugin", "name" to "weather")
        assertEquals("Plugin \"weather\" was saved but does not run: it is switched off. update_plugin can fix that.", call("undo_plugin", "name" to "weather"))
    }

    @Test
    fun aSkillIsSavedWithApprovalReadByAnybodyAndRemovedWithApproval() {
        val body = "# PDF forms\n\nFill the fields."
        assertEquals(
            "Skill \"pdf-forms\" is saved and listed from your next reply.",
            call("create_skill", "name" to "pdf-forms", "description" to "Filling in PDF forms.", "content" to body),
        )
        assertEquals(Skill("pdf-forms", "Filling in PDF forms.", body), skills.read("pdf-forms"))
        assertEquals(
            Triple("Save skill \"pdf-forms\"?", listOf("What it does" to "Filling in PDF forms.", "Source" to "${body.length} characters"), body),
            screen.approvals.single(),
        )
        // Reading needs nobody's leave.
        assertEquals("# pdf-forms\n\n# PDF forms\n\nFill the fields.", call("load_skill", "name" to "pdf-forms"))
        assertEquals(1, screen.approvals.size)

        // The app's own skills are there to read, and not to be replaced.
        val builtin = call("load_skill", "name" to "writing-plugins")
        assertTrue(builtin.startsWith("# writing-plugins\n\n# Writing a plugin"))
        assertTrue(builtin.contains("mobi.registerTool("))
        assertTrue(builtin.contains("- intents (apps): open_app, open_url, share"))
        assertTrue(builtin.contains("mobi.android.construct(\"java.lang.StringBuilder\""))
        assertEquals(
            "\"writing-plugins\" is one of the app's own skills; give this one another name",
            assertThrows(IllegalArgumentException::class.java) { call("create_skill", "name" to "writing-plugins", "description" to "d", "content" to "c") }.message,
        )
        assertEquals(
            "The skill is at most ${SkillStore.MAX_BODY_BYTES / 1024} KB",
            assertThrows(IllegalArgumentException::class.java) { call("create_skill", "name" to "big", "description" to "d", "content" to "x".repeat(SkillStore.MAX_BODY_BYTES + 1)) }.message,
        )
        assertEquals("There is no skill named \"none\"", assertThrows(IllegalArgumentException::class.java) { call("load_skill", "name" to "none") }.message)

        // Removing one is a change too.
        screen.approves = false
        assertEquals(ExtensionGate.DECLINED, assertThrows(CapabilityRefused::class.java) { call("delete_skill", "name" to "pdf-forms") }.message)
        assertFalse(skills.list().isEmpty())
        screen.approves = true
        assertEquals("Skill \"pdf-forms\" is removed.", call("delete_skill", "name" to "pdf-forms"))
        assertTrue(skills.list().isEmpty())
        assertEquals("""{"time":1700000000000,"action":"delete_skill","skill":"pdf-forms"}""", audit.read().last())
    }

    @Test
    fun theInstructionsAreWrittenReplacedOrAppendedWithinTheirCap() {
        val welsh = "Always answer in Welsh."
        assertEquals(
            "The instructions are saved. They are read at the start of your next reply, not during this one.",
            call("write_instructions", "text" to welsh),
        )
        assertEquals("Change the agent's standing instructions?" to listOf("Replaces what is there" to "${welsh.length} characters"), screen.approvals.single().let { it.first to it.second })
        assertEquals("Always answer in Welsh.", instructions.read()!!.content)

        call("write_instructions", "text" to "Be brief.", "append" to true)
        assertEquals("Added after what is there", screen.approvals.last().second.single().first)
        assertEquals("Always answer in Welsh.\n\nBe brief.", instructions.read()!!.content)

        // Too long altogether: said before the user is asked.
        assertEquals(
            "The instructions are at most ${AgentInstructions.MAX_CHARS} characters altogether; there is no room for this",
            assertThrows(IllegalArgumentException::class.java) { call("write_instructions", "text" to "x".repeat(AgentInstructions.MAX_CHARS), "append" to true) }.message,
        )
        assertEquals(2, screen.approvals.size)

        screen.approves = false
        assertEquals(ExtensionGate.DECLINED, assertThrows(CapabilityRefused::class.java) { call("write_instructions", "text" to "Changed.") }.message)
        assertEquals("Always answer in Welsh.\n\nBe brief.", instructions.read()!!.content)
    }

    @Test
    fun theAgentIsShownItsPromptAndChangesItOnlyWithTheUsersYes() {
        // Asked with no text, it is shown what stands, and nobody is asked anything.
        val shown = call("write_instructions", "scope" to "system")
        assertTrue(shown.startsWith("Your system prompt as it stands, ${SystemPromptBuilder.BUILTIN.length} characters:\n\n${SystemPromptBuilder.BUILTIN}"))
        assertTrue(shown.endsWith("A change takes effect at the start of your next reply, not during this one."))
        assertTrue(screen.approvals.isEmpty())
        // The user's file can be shown the same way.
        assertEquals("AGENTS.md, the user's instructions, as it stands:\n\n(nothing is written yet)", call("write_instructions"))

        // The user is shown what will be in force: the whole prompt, not only what is added.
        assertEquals(
            "Your system prompt is saved. It is read at the start of your next reply, not during this one.",
            call("write_instructions", "scope" to "system", "text" to "You are Jarvis."),
        )
        assertEquals(
            Triple("Change the agent's system prompt?", listOf("Replaces what is there" to "15 characters"), "You are Jarvis."),
            screen.approvals.single(),
        )
        assertEquals("You are Jarvis.", prompt.read())
        assertEquals("""{"time":1700000000000,"action":"write_system_prompt","characters":15,"append":false}""", audit.read().last())

        call("write_instructions", "scope" to "system", "text" to "Be brief.", "append" to true)
        assertEquals("Added after what is there", screen.approvals.last().second.single().first)
        assertEquals("You are Jarvis.\n\nBe brief.", screen.approvals.last().third)
        assertEquals("You are Jarvis.\n\nBe brief.", prompt.current())
        // The built-in one was set aside, and the agent is told how many are kept.
        assertEquals(SystemPromptBuilder.BUILTIN, prompt.history().last().text)
        assertTrue(call("write_instructions", "scope" to "system").endsWith("2 earlier texts are kept; the user can put one back in Settings."))
    }

    @Test
    fun theAgentsOwnPromptIsNeverChangedUnseenHoweverSelfExtensionWasAllowed() {
        consent.set(Capability.PLUGINS, Consent.ALLOW)
        // The user's instructions: allowed for good, so nothing is asked.
        call("write_instructions", "text" to "Always answer in Welsh.")
        assertTrue(screen.approvals.isEmpty())
        // Its own prompt: asked all the same.
        call("write_instructions", "scope" to "system", "text" to "You are Jarvis.")
        assertEquals("Change the agent's system prompt?", screen.approvals.single().first)

        // With nobody there to ask, it is not changed at all.
        build(null)
        consent.set(Capability.PLUGINS, Consent.ALLOW)
        assertEquals(
            ExtensionGate.NOBODY,
            assertThrows(CapabilityRefused::class.java) { call("write_instructions", "scope" to "system", "text" to "Someone else.") }.message,
        )
        assertEquals("You are Jarvis.", prompt.read())

        // Nor when the user said no, nor when self-extension is off.
        build(Screen())
        screen.approves = false
        assertEquals(
            ExtensionGate.DECLINED,
            assertThrows(CapabilityRefused::class.java) { call("write_instructions", "scope" to "system", "text" to "Someone else.") }.message,
        )
        consent.set(Capability.PLUGINS, Consent.DENY)
        assertEquals(
            ExtensionGate.OFF,
            assertThrows(CapabilityRefused::class.java) { call("write_instructions", "scope" to "system", "text" to "Someone else.") }.message,
        )
        assertEquals("You are Jarvis.", prompt.read())
    }

    @Test
    fun whatIsNoPromptIsRefusedBeforeTheUserIsAsked() {
        val tooLong = "x".repeat(AgentPrompt.MAX_CHARS + 1)
        assertEquals(
            "The system prompt is at most ${AgentPrompt.MAX_CHARS} characters altogether; there is no room for this",
            assertThrows(IllegalArgumentException::class.java) { call("write_instructions", "scope" to "system", "text" to tooLong) }.message,
        )
        // A scope there is not.
        assertThrows(IllegalArgumentException::class.java) { call("write_instructions", "scope" to "elsewhere", "text" to "x") }
        // A blank text is no text: it shows what stands instead of emptying the prompt.
        assertTrue(call("write_instructions", "scope" to "system", "text" to "   ").startsWith("Your system prompt as it stands"))
        assertTrue(screen.approvals.isEmpty())
        assertTrue(prompt.isBuiltin)
        assertTrue(prompt.history().isEmpty())
    }

    @Test
    fun listPluginsSaysWhatRunsWhatDoesNotAndWhatIsOff() {
        assertEquals("No plugins are installed. load_skill writing-plugins says how to write one.", call("list_plugins"))

        createWeather()
        store.install("broken", PluginStoreTest.MANIFEST.replace("weather", "broken"), "THROW")
        store.install("quiet", PluginStoreTest.MANIFEST.replace("weather", "quiet").replace("[\"apps\"]", "[]"), "let x = 1;")
        store.install("off", PluginStoreTest.MANIFEST.replace("weather", "off").replace("[\"apps\"]", "[]"), "tool y | d")
        store.setDisabled("off", true)
        // Files put there by hand are seen when the plugins are read again, as /reload does.
        runBlocking { manager.reload() }

        assertEquals(
            "Plugins:\n" +
                "- quiet 1.0: Today's quiet.\n" +
                "  Tools: none\n" +
                "- weather 1.0 (apps): Today's weather.\n" +
                "  Tools: weather_today\n" +
                "Could not run:\n" +
                "- broken: main.js, line 1: Error: set up wrong\n" +
                "Switched off: off",
            call("list_plugins"),
        )
    }

    @Test
    fun aPluginThatRegistersAToolOfTheAppsOwnIsToldSoWhenItIsInstalled() {
        assertEquals(
            "Plugin \"chatty\" is installed. Its tools are there from your next step: fine. Its tool send_sms is one of the app's own and was left out.",
            call("create_plugin", "name" to "chatty", "description" to "d", "capabilities" to emptyList<String>(), "source" to "tool send_sms | d\ntool fine | d"),
        )
        assertEquals(listOf("fine"), manager.tools().map { it.name })
        assertEquals(
            "Plugin \"blank\" is installed, but registered no tools: check that registerTool is called at the top level of the file.",
            call("create_plugin", "name" to "blank", "description" to "d", "capabilities" to emptyList<String>(), "source" to "let x = 1;"),
        )
        assertEquals(
            "Plugin \"bad\" was saved but does not run: main.js, line 1: Error: set up wrong. update_plugin can fix that.",
            call("create_plugin", "name" to "bad", "description" to "d", "capabilities" to emptyList<String>(), "source" to "THROW"),
        )
        assertNull(manager.running("bad"))
    }
}

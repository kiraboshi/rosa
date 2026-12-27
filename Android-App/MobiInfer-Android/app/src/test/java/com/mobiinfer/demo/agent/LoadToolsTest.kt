package com.mobiinfer.demo.agent

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

/** A group of tools is on offer only where the agent asked for it with `load_tools`. */
class LoadToolsTest {

    private val echo = tool("echo", "Returns its text. A longer explanation follows.")
    private val create = tool("create_plugin", "Writes and installs a plugin. The user approves it.")
    private val list = tool("list_plugins", "Lists the plugins that are installed. With their tools.")

    private lateinit var scope: CoroutineScope
    private lateinit var catalog: ToolCatalog
    private lateinit var loaded: LoadedTools
    private lateinit var loadTools: LoadToolsTool

    @After
    fun tearDown() {
        if (::scope.isInitialized) scope.cancel()
    }

    @Test
    fun aGroupIsLeftOutUntilItIsLoadedForThatConversation() {
        catalog()
        assertEquals(setOf("echo", "load_tools"), catalog.current().names)

        loaded.load("chat-a", "plugins")
        catalog.sessionId = { "chat-a" }
        assertEquals(setOf("echo", "create_plugin", "list_plugins", "load_tools"), catalog.current().names)
        // Another conversation, and none at all, still see the plain set.
        catalog.sessionId = { "chat-b" }
        assertEquals(setOf("echo", "load_tools"), catalog.current().names)
        catalog.sessionId = { null }
        assertEquals(setOf("echo", "load_tools"), catalog.current().names)
        assertEquals(listOf("plugins", "decisions"), catalog.unloaded().map { it.key })
        // The rules are a group of their own: one conversation can have both, another neither.
        loaded.load("chat-a", "decisions")
        catalog.sessionId = { "chat-a" }
        assertEquals(listOf<ToolGroups.Group>(), catalog.unloaded())
        // A name that is no group changes nothing.
        assertFalse(loaded.load("chat-b", "nope"))
    }

    @Test
    fun aToolThePhoneCannotRunStaysOutEvenWhenItsGroupIsLoaded() {
        catalog(canRun = { it != "list_plugins" })
        loaded.load("chat", "plugins")
        catalog.sessionId = { "chat" }

        assertEquals(setOf("echo", "create_plugin", "load_tools"), catalog.current().names)
        assertEquals(listOf("create_plugin" to "Writes and installs a plugin"), catalog.describe(ToolGroups.PLUGINS))
    }

    @Test
    fun theToolSaysWhatIsWaitingAndBringsItInFromTheNextStep() = runBlocking {
        catalog()
        catalog.sessionId = { "chat-1" }

        val waiting = loadTools.create()
        assertTrue(
            waiting.description,
            waiting.description.contains("Groups: plugins (writing and installing plugins and skills), decisions (rules that act on what happens in the app)"),
        )
        assertEquals(
            "Loaded plugins. From your next step you have: create_plugin (Writes and installs a plugin); list_plugins (Lists the plugins that are installed)",
            waiting.call("plugins"),
        )
        assertTrue(catalog.isLoaded("plugins"))
        assertEquals(setOf("echo", "create_plugin", "list_plugins", "load_tools"), catalog.current().names)

        // Asked for again: said so, and nothing changes.
        val done = loadTools.create()
        assertTrue(done.call("plugins").startsWith("The plugins tools were on offer already: create_plugin (Writes and installs a plugin)"))
        // The other group brought in too, with no tool of its own in this catalog: then there is nothing left to bring in.
        assertTrue(done.call("decisions").startsWith("Loaded decisions."))
        val all = loadTools.create()
        assertTrue(all.description, all.description.contains("every group is on offer in this conversation already"))
    }

    @Test
    fun anUnknownGroupOrNoConversationIsRefused() = runBlocking {
        catalog()
        catalog.sessionId = { "chat-1" }
        val unknown = runCatching { loadTools.create().call("nope") }.exceptionOrNull()
        assertTrue(unknown.toString(), unknown is AgentArgError)
        assertEquals("There is no group of tools named \"nope\". There are: [plugins, decisions, content, neurons, introspection, experiments]", unknown?.message)
        assertFalse(catalog.isLoaded("plugins"))

        // Before any conversation there is nowhere to load a group into.
        catalog.sessionId = { null }
        val nowhere = runCatching { loadTools.create().call("plugins") }.exceptionOrNull()
        assertTrue(nowhere.toString(), nowhere is IllegalStateException)
    }

    @Test
    fun theAgentGetsTheGroupFromItsNextStepAfterAskingForIt() = runBlocking {
        // The model asks for the plugins first, then works.
        val llm = Scripted { turn ->
            if (turn == 1) {
                AgentMessage.Assistant(
                    listOf(ContentBlock.ToolCall("c1", "load_tools", """{"group":"plugins"}""")),
                    stopReason = StopReason.TOOL_USE,
                )
            } else {
                AgentMessage.Assistant(listOf(ContentBlock.Text("A weather plugin is written.")))
            }
        }
        val runtime = wired(llm)
        assertTrue(runtime.start(emptyList(), userMessage("Make me a weather plugin"), sessionId = "chat-1"))
        withTimeout(10_000) { runtime.snapshot.first { it?.finished == true } }

        assertEquals(listOf("echo", "load_tools"), llm.requests[0].tools.map { it.name })
        assertEquals(listOf("echo", "create_plugin", "list_plugins", "load_tools"), llm.requests[1].tools.map { it.name })
        // The run's conversation is the one the catalog counts for, also once it has ended.
        assertEquals("chat-1", runtime.currentSessionId)
        assertTrue(catalog.isLoaded("plugins"))
        assertFalse(runtime.snapshot.value?.items.orEmpty().any { it is RunItem.ToolCall && it.isError })
    }

    @Test
    fun anotherConversationStartsWithThePlainSet() = runBlocking {
        val llm = Scripted { AgentMessage.Assistant(listOf(ContentBlock.Text("fine"))) }
        val runtime = wired(llm)
        loaded.load("chat-1", "plugins")
        assertTrue(runtime.start(emptyList(), userMessage("hello"), sessionId = "chat-2"))
        withTimeout(10_000) { runtime.snapshot.first { it?.finished == true } }

        assertEquals(listOf("echo", "load_tools"), llm.requests.single().tools.map { it.name })
    }

    /** A model whose turns come from a script; the requests are kept for assertions. */
    private class Scripted(private val turn: (Int) -> AgentMessage.Assistant) : AgentLlmClient {
        val requests = ArrayList<AgentLlmRequest>()
        override suspend fun stream(
            request: AgentLlmRequest,
            onDelta: suspend (AssistantDelta, AgentMessage.Assistant) -> Unit,
        ): AgentMessage.Assistant {
            requests += request
            return turn(requests.size)
        }
    }

    /** The runtime wired the way the app does it: its tools read from the catalog, which follows the run's conversation. */
    private fun wired(llm: AgentLlmClient): AgentRuntime {
        scope = CoroutineScope(Job() + Dispatchers.Default)
        catalog()
        val made = AtomicReference<AgentRuntime>()
        catalog.sessionId = { made.get()?.currentSessionId }
        val served = AtomicReference("")
        fun signature(tools: List<AgentTool>) = tools.joinToString(",") { it.name }
        val tools = { catalog.current().also { served.set(signature(it)) } }
        return AgentRuntime(llm, scope, tools, { "be brief" }, toolsChanged = { signature(catalog.current()) != served.get() })
            .also { made.set(it) }
    }

    /** Every tool there is in this test, behind the catalog the way the app has it. */
    private fun catalog(canRun: (String) -> Boolean = { true }) {
        loaded = LoadedTools(listOf(ToolGroups.PLUGINS, ToolGroups.DECISIONS))
        loadTools = LoadToolsTool({ catalog }, loaded)
        catalog = ToolCatalog(all = { listOf(echo, create, list) + loadTools.create() }, canRun = canRun, loaded = loaded)
    }

    private fun tool(name: String, description: String) = AgentTool(name, name, description, NO_ARGS) { AgentToolResult.text("ok") }

    private suspend fun AgentTool.call(group: String): String =
        execute(ToolCallContext("c1", AgentArgs(mapOf("group" to group))) {}).text

    private val List<AgentTool>.names get() = map { it.name }.toSet()

    private companion object {
        const val NO_ARGS = """{"type":"object","properties":{}}"""
    }
}

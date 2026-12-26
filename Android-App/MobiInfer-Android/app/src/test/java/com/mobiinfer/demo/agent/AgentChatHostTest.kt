package com.mobiinfer.demo.agent

import android.content.ContextWrapper
import com.mobiinfer.demo.ChatMessage
import com.mobiinfer.demo.ConversationStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** The assistant's thread, run and saved with no chat screen at all. */
class AgentChatHostTest {

    /** A model whose turns come from a script; the requests are kept for assertions. */
    private class Scripted(private val turn: suspend (Int) -> AgentMessage.Assistant) : AgentLlmClient {
        val requests = ArrayList<AgentLlmRequest>()
        override suspend fun stream(
            request: AgentLlmRequest,
            onDelta: suspend (AssistantDelta, AgentMessage.Assistant) -> Unit,
        ): AgentMessage.Assistant {
            requests += request
            return turn(requests.size)
        }
    }

    /** The assistant's thread, as a conversation store keeps it. */
    private class FakeStore : AgentChatHost.Store {
        val threads = HashMap<String, MutableList<ChatMessage>>()
        val names = HashMap<String, String>()
        val saves = ArrayList<Pair<String, List<ChatMessage>>>()
        var failWrites = false

        override fun load(thread: String): MutableList<ChatMessage> = threads[thread]?.let { ArrayList(it) } ?: mutableListOf()

        override fun save(thread: String, messages: List<ChatMessage>) {
            if (failWrites) throw IOException("disk full")
            threads[thread] = ArrayList(messages)
            saves += thread to messages.toList()
        }

        override fun name(thread: String, title: String) {
            names[thread] = title
        }

        override fun transcript(thread: String): AgentTranscript? = null
    }

    /** The store asks the context only for its files directory, and the host's adapter for the app context. */
    private class FilesDirContext(private val dir: File) : ContextWrapper(null) {
        override fun getFilesDir(): File = dir
        override fun getApplicationContext(): android.content.Context = this
    }

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val gate = CompletableDeferred<Unit>()
    private val gate2 = CompletableDeferred<Unit>()

    /** Waits for [gate] before answering; used to hold a run open. */
    private val slow = AgentTool("slow", "Slow", "Waits for a gate", NO_ARGS) {
        gate.await()
        AgentToolResult.text("finally")
    }

    private val echo = AgentTool("echo", "Echo", "Returns its text", TEXT_ARG) { AgentToolResult.text(args.string("text")) }

    private val store = FakeStore()
    private lateinit var llm: Scripted
    private lateinit var scope: CoroutineScope
    private lateinit var runtime: AgentRuntime
    private lateinit var host: AgentChatHost
    private var thread = AgentChatHost.DEFAULT_THREAD_ID

    private val labels = AgentRunRenderer.Labels(stopped = { "Stopped" }, failed = { "The agent stopped: $it" }, fellBack = { "Answered on the device" })

    @Before
    fun setUp() {
        ConversationStore.invalidateIndexCacheForTest()
        thread = AgentChatHost.DEFAULT_THREAD_ID
        scope = CoroutineScope(Job() + Dispatchers.Default)
    }

    @After
    fun tearDown() {
        scope.cancel()
        ConversationStore.invalidateIndexCacheForTest()
    }

    /** A host whose model answers by the script, on a store of its own. */
    private fun makeHost(script: suspend (Int) -> AgentMessage.Assistant, ready: Boolean = true): AgentChatHost {
        llm = Scripted(script)
        runtime = AgentRuntime(llm, scope, { listOf(echo, slow) }, { "be brief" })
        return AgentChatHost(
            runtime = runtime,
            scope = scope,
            store = store,
            threadId = { thread },
            freshThread = { ConversationStore.newDraftId().also { thread = it } },
            ready = { ready },
            threadTitle = "Assistant",
            labels = labels,
        ).also { host = it }
    }

    /** A host on the app's own conversation store, under a temporary directory. */
    private fun makeHostOnAppStore(context: android.content.Context) {
        llm = Scripted(quick())
        runtime = AgentRuntime(llm, scope, { listOf(echo, slow) }, { "be brief" })
        host = AgentChatHost(
            runtime = runtime,
            scope = scope,
            store = AgentChatHost.AppStore(context),
            threadId = { thread },
            freshThread = { thread },
            ready = { true },
            threadTitle = "Assistant",
            labels = labels,
        )
    }

    /** The model's first turn: some text and a call of [tool], which comes back at once. */
    private fun calling(tool: String) = AgentMessage.Assistant(
        listOf(
            ContentBlock.Text("Looking."),
            ContentBlock.ToolCall("c1", tool, if (tool == "echo") """{"text":"hi"}""" else "{}"),
        ),
        stopReason = StopReason.TOOL_USE,
    )

    private fun answer(text: String) = AgentMessage.Assistant(listOf(ContentBlock.Text(text)))

    /** Looks something up and answers; over in two turns. */
    private fun quick(): suspend (Int) -> AgentMessage.Assistant = { index -> if (index == 1) calling("echo") else answer("Done.") }

    private fun awaitUntil(condition: () -> Boolean) = runBlocking {
        withTimeout(5_000) { while (!condition()) delay(10) }
    }

    /** Waits for the run in flight to end. */
    private fun runToEnd(): RunSnapshot = runBlocking {
        withTimeout(5_000) { runtime.snapshot.first { it?.finished == true } }!!
    }

    /**
     * Waits for the run started since [before] was taken to end, and for the
     * host to have written the thread. A short run can be over before anyone
     * sees it going, so what is waited on is the result, not the run.
     */
    private fun awaitSettled(before: RunSnapshot?) {
        awaitUntil {
            val now = runtime.snapshot.value
            now != null && now !== before && now.finished && runtime.resultTaken
        }
    }

    private fun sendAndSettle(text: String): AgentChatHost.Result {
        val before = runtime.snapshot.value
        val result = host.send(text)
        awaitSettled(before)
        return result
    }

    /** What the thread says, in order: the words of each turn, and nothing for a tool card. */
    private fun said(messages: List<ChatMessage>): List<String> = messages.map {
        when (it) {
            is ChatMessage.AiMessage -> it.text
            is ChatMessage.UserMessage -> it.text
            else -> ""
        }
    }

    private val lookUpTheWeather = listOf("look up the weather", "Looking.", "", "Done.")

    private fun awaitToolRunning() {
        awaitUntil { runtime.snapshot.value?.items?.any { it is RunItem.ToolCall && it.state == ToolCallState.RUNNING } == true }
    }

    @Test
    fun withNoScreenATextStartsARunOnTheAssistantThreadAndSavesIt() {
        val host = makeHost(quick())

        assertEquals(AgentChatHost.Result.Started, sendAndSettle("  look up the weather "))

        assertEquals("assistant", runtime.snapshot.value?.sessionId)
        val saved = store.threads.getValue("assistant")
        assertEquals(lookUpTheWeather, said(saved))
        assertEquals("echo", (saved[2] as ChatMessage.ToolCall).name)
        assertEquals(saved.size, saved.map { it.id }.distinct().size)
        // Written once, at the end, and named then.
        assertEquals(1, store.saves.size)
        assertEquals("Assistant", store.names["assistant"])
        assertEquals(1, host.revision)
        assertFalse(host.unsaved)
    }

    @Test
    fun theModelSeesWhatTheThreadAlreadyHolds() {
        makeHost(script = { answer("ok") })

        sendAndSettle("first")
        sendAndSettle("second")

        assertEquals(2, llm.requests.size)
        assertEquals(
            listOf("first", "ok", "second"),
            llm.requests[1].messages.map { message ->
                when (message) {
                    is AgentMessage.User -> message.text
                    is AgentMessage.Assistant -> message.text
                    else -> "?"
                }
            },
        )
    }

    @Test
    fun textSentWhileARunGoesIsReadAfterItsCurrentStep() {
        makeHost(slowStart())
        assertEquals(AgentChatHost.Result.Started, host.send("start this"))
        awaitToolRunning()

        assertEquals(AgentChatHost.Result.Steered, host.send("and this too"))

        gate.complete(Unit)
        val snapshot = runToEnd()
        assertEquals(2, snapshot.items.count { it is RunItem.Prompt })
        // The model met the second text after the tool's result.
        assertEquals("and this too", (llm.requests[1].messages.last() as AgentMessage.User).text)
    }

    @Test
    fun whileTheAgentWorksInAnotherConversationTheTextWaitsForIt() {
        makeHost(slowStart())
        assertTrue(runtime.start(emptyList(), userMessage("elsewhere"), "chat-2"))
        awaitToolRunning()

        assertEquals(AgentChatHost.Result.Queued, host.send("mine"))
        gate.complete(Unit)
        assertEquals("chat-2", runToEnd().sessionId)
        // Nothing was started or kept for the assistant meanwhile.
        assertTrue(store.threads.isEmpty())

        val before = runtime.snapshot.value
        assertEquals(AgentChatHost.Result.Started, host.sendParked()!!)
        awaitSettled(before)
        assertEquals("assistant", runtime.snapshot.value?.sessionId)
        assertEquals("mine", said(store.threads.getValue("assistant")).first())
        // Nothing else was waiting.
        assertNull(host.sendParked())
    }

    @Test
    fun withNothingLoadedToRunOnTheTextIsHandedToTheApp() {
        makeHost(quick(), ready = false)

        val result = host.send("hello") as AgentChatHost.Result.HandedOver

        assertEquals("hello", result.text)
        assertFalse(runtime.isRunning)
        assertFalse(host.takeContextMoved())
    }

    @Test
    fun aScreenShowingTheThreadSendsTheTextItself() {
        makeHost(quick())
        val asked = ArrayList<String>()
        host.showScreen("assistant") { text ->
            asked += text
            true
        }

        assertEquals(AgentChatHost.Result.Started, host.send("from the bubble"))

        assertEquals(listOf("from the bubble"), asked)
        assertFalse(runtime.isRunning)
        assertTrue(store.threads.isEmpty())
        assertFalse(host.takeContextMoved())
    }

    @Test
    fun aScreenThatCannotStartTheRunStillHasItDrawnAndSavedByTheHost() {
        makeHost(quick())
        // The screen says it cannot send right now, but it is in front on the thread.
        host.showScreen("assistant") { false }

        assertEquals(AgentChatHost.Result.Started, sendAndSettle("from the bubble"))

        assertEquals(listOf("from the bubble", "Looking.", "", "Done."), said(store.threads.getValue("assistant")))
        assertTrue(host.takeContextMoved())

        // Taken once: the screen that resumes replays its own conversation a single time.
        assertFalse(host.takeContextMoved())
    }

    @Test
    fun whenAScreenShowsTheThreadDuringARunItSavesTheResultInsteadOfTheHost() {
        // The first turn waits for the gate, the second for another: the run is held
        // open on both sides of the moment the screen appears.
        makeHost(
            script = { index ->
                if (index == 1) calling("slow") else {
                    gate2.await()
                    answer("Done.")
                }
            },
        )
        host.send("start this")
        awaitToolRunning()

        host.showScreen("assistant") { true }
        gate.complete(Unit)
        // The host let go of the run: what it shows is the saved thread again, and nothing was saved.
        awaitUntil { runBlocking { host.history() }.isEmpty() }

        gate2.complete(Unit)
        runToEnd()

        // The screen draws the run and saves the thread; the host leaves both to it.
        assertFalse(runtime.resultTaken)
        assertTrue(store.threads.isEmpty())
    }

    @Test
    fun aScreenForAnotherConversationIsNotAsked() {
        makeHost(quick())
        val asked = ArrayList<String>()
        host.showScreen("some-other-chat") { text ->
            asked += text
            true
        }

        assertEquals(AgentChatHost.Result.Started, sendAndSettle("from the bubble"))

        assertTrue(asked.isEmpty())
        assertEquals(1, store.threads.size)
    }

    @Test
    fun newKeepsTheThreadInTheHistoryAndStartsAnother() {
        makeHost(quick())
        sendAndSettle("first")

        assertEquals(AgentChatHost.Result.NewThread, host.send("/new"))
        val fresh = host.thread()
        assertNotEquals("assistant", fresh)
        sendAndSettle("in the new one")

        assertEquals(listOf("first", "Looking.", "", "Done."), said(store.threads.getValue("assistant")))
        assertEquals("in the new one", said(store.threads.getValue(fresh)).first())
        assertEquals("Assistant", store.names["assistant"])
        assertEquals("Assistant", store.names[fresh])
    }

    @Test
    fun newIsRefusedWhileARunGoes() {
        makeHost(slowStart())
        host.send("start this")
        awaitToolRunning()

        assertEquals(AgentChatHost.Result.Busy, host.send("/new"))
        assertEquals(AgentChatHost.DEFAULT_THREAD_ID, host.thread())
    }

    @Test
    fun compactIsPassedOnAndBlankTextIsIgnored() {
        makeHost(quick())

        assertEquals(AgentChatHost.Result.Compact, host.send("/compact"))
        assertEquals(AgentChatHost.Result.Ignored, host.send("   "))
        assertFalse(runtime.isRunning)
    }

    @Test
    fun aRunThatGivesUpIsSavedWithWhatWentWrong() {
        makeHost(script = { throw IllegalStateException("boom") })

        sendAndSettle("try this")

        val saved = store.threads.getValue("assistant")
        assertEquals(2, saved.size)
        val last = saved.last() as ChatMessage.AiMessage
        assertTrue(last.status.orEmpty(), last.status.orEmpty().contains("boom"))
    }

    @Test
    fun theIdleThreadIsWhatWasSavedAndTheLiveOneWhatIsDrawn() {
        makeHost(slowStart())
        host.send("start this")
        awaitToolRunning()
        // Mid-run nothing of the end is saved: the thread as drawn is what is shown.
        awaitUntil { runBlocking { host.history() }.size == 3 }

        gate.complete(Unit)
        runToEnd()
        awaitUntil { runtime.resultTaken }
        awaitUntil { runBlocking { host.history() }.size == 4 }
    }

    @Test
    fun aWriteThatFailsIsReportedWhileTheRunStillEnds() {
        makeHost(quick())
        store.failWrites = true

        sendAndSettle("first")

        assertTrue(host.unsaved)
        assertTrue(runtime.resultTaken)
        assertEquals(0, host.revision)

        // The next run is written, and the flag goes with it.
        store.failWrites = false
        sendAndSettle("second")
        assertFalse(host.unsaved)
        assertEquals(1, host.revision)
    }

    @Test
    fun withTheAppsOwnStoreAThreadIsSavedAndListed() {
        val context = FilesDirContext(tempFolder.root)
        makeHostOnAppStore(context)

        sendAndSettle("look up the weather")

        assertEquals(lookUpTheWeather, said(ConversationStore.load(context, "assistant")))
        assertEquals("assistant", ConversationStore.list(context).single().id)
    }

    @Test
    fun withTheAppsOwnStoreTheThreadIsNamedOnceItIsListed() {
        // The store rewrites its index by renaming over it, which Windows does not allow.
        Assume.assumeFalse(System.getProperty("os.name", "").startsWith("Windows"))
        val context = FilesDirContext(tempFolder.root)
        makeHostOnAppStore(context)

        sendAndSettle("look up the weather")

        val meta = ConversationStore.findMeta(context, "assistant")!!
        assertEquals("Assistant", meta.title)
        assertTrue(meta.customTitle)
        assertFalse(host.unsaved)
        assertEquals(1, host.revision)
    }

    /** Looks something up in a call that waits for the gate; holds a run open. */
    private fun slowStart(): suspend (Int) -> AgentMessage.Assistant = { index -> if (index == 1) calling("slow") else answer("Done.") }

    companion object {
        const val NO_ARGS = """{"type":"object","properties":{}}"""
        const val TEXT_ARG = """{"type":"object","required":["text"],"properties":{"text":{"type":"string"}}}"""
    }
}

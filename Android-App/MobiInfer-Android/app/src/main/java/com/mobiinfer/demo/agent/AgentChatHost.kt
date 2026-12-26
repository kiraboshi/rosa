package com.mobiinfer.demo.agent

import android.content.Context
import com.mobiinfer.demo.ChatMessage
import com.mobiinfer.demo.ConversationStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

/**
 * The assistant behind the bubble: a conversation of its own that needs no
 * chat screen.
 *
 * Text sent here is a run of the agent runtime on the assistant's thread. A
 * chat screen showing that thread takes part as it does for any conversation.
 * With none, this host owns the run: it draws the run into the thread, saves
 * the thread while the run goes and at its end, and marks the result taken,
 * as the screen would have.
 *
 * The bubble always acts as the agent, whatever the chat's Agent toggle says.
 */
internal class AgentChatHost(
    private val runtime: AgentRuntime,
    private val scope: CoroutineScope,
    /** Where the assistant's thread lives. */
    private val store: Store,
    /** The conversation the assistant writes in right now. */
    private val threadId: () -> String,
    /** Starts the assistant on a fresh conversation and returns its id; the one before stays in the history. */
    private val freshThread: () -> String,
    /** True when a run can start with no chat screen: the model is loaded on the loopback server. */
    private val ready: () -> Boolean,
    /** What the assistant's threads are called in the history. */
    private val threadTitle: String,
    private val labels: AgentRunRenderer.Labels,
) {
    /** Where the assistant's thread is kept. */
    interface Store {
        fun load(thread: String): MutableList<ChatMessage>
        fun save(thread: String, messages: List<ChatMessage>)

        /** Gives the thread its name in the history list, once it is in there. */
        fun name(thread: String, title: String)

        /** The agent's own record of the thread, kept beside it; null when there is none. */
        fun transcript(thread: String): AgentTranscript?
    }

    /** The app's conversation store, which is where the thread lives. */
    class AppStore(context: Context) : Store {
        private val app = context.applicationContext

        override fun load(thread: String): MutableList<ChatMessage> = ConversationStore.load(app, thread)
        override fun save(thread: String, messages: List<ChatMessage>) = ConversationStore.save(app, thread, messages)
        override fun name(thread: String, title: String) {
            if (ConversationStore.findMeta(app, thread)?.customTitle != true) ConversationStore.rename(app, thread, title)
        }
        override fun transcript(thread: String): AgentTranscript? =
            ConversationStore.agentTranscriptFile(app, thread)?.let { AgentTranscript(it) }
    }

    sealed class Result {
        /** A run started on the assistant's thread. */
        data object Started : Result()
        /** Queued for the run going on; the agent reads it after its current step. */
        data object Steered : Result()
        /** The agent is busy in another conversation; the text waits here until that run ends. */
        data object Queued : Result()
        /** Nothing can be done right now, such as starting over while a run goes. */
        data object Busy : Result()
        /** Nothing is loaded to run on; the app was asked to take the text. */
        class HandedOver(val text: String) : Result()
        /** The thread so far stays in the history; the next message begins a new one. */
        data object NewThread : Result()
        /** The earlier turns are summarised before the agent's next reply. */
        data object Compact : Result()
        data object Ignored : Result()
    }

    /** The chat screen showing the assistant's thread, and which thread that is. */
    @Volatile
    private var showing: Pair<String, Screen>? = null

    /** True from handing a run to the runtime until its drawing here ends. */
    @Volatile
    private var headless = false

    @Volatile
    private var parked: String? = null

    /** The thread as a run going on here has drawn it so far. */
    @Volatile
    private var drawn: List<ChatMessage>? = null

    @Volatile
    private var contextElsewhere = false

    /** Rises whenever the thread was written here, for a screen that shows it to notice. */
    private val writes = AtomicInteger()

    /** True when the last attempt to write the thread failed; the transcript holds every message all the same. */
    @Volatile
    var unsaved: Boolean = false
        private set

    companion object {
        /** The assistant's first thread, before its first `/new`. */
        const val DEFAULT_THREAD_ID = "assistant"
        private const val SAVE_EVERY_MS = 2_000L
    }

    /** How many times the thread was written here; a screen compares it with what it has seen. */
    val revision: Int get() = writes.get()

    fun thread(): String = threadId()

    /**
     * True when a run started here left the model holding the assistant's
     * conversation rather than the screen's. Taken by the screen that resumes,
     * so it replays its own conversation before the next plain turn.
     */
    fun takeContextMoved(): Boolean {
        val moved = contextElsewhere
        contextElsewhere = false
        return moved
    }

    /** The screen is in front on [thread]; it then draws and saves runs there itself. */
    fun showScreen(thread: String, screen: Screen) {
        showing = thread to screen
    }

    fun hideScreen(screen: Screen) {
        if (showing?.second === screen) showing = null
    }

    /**
     * Sends [text] as the user would. A rule's prompt action passes
     * [byDecision]: the run it starts is then marked as the rule's doing, so
     * no rule prompts or steers from what it produces.
     */
    fun send(text: String, byDecision: Boolean = false): Result {
        when (SlashCommand.parse(text)) {
            SlashCommand.New -> return if (newThread()) Result.NewThread else Result.Busy
            SlashCommand.Compact -> {
                runtime.requestCompaction()
                return Result.Compact
            }
            else -> Unit
        }
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return Result.Ignored
        val thread = thread()
        if (runtime.isRunning || headless) {
            val runningFor = runtime.snapshot.value?.sessionId
            if (runningFor != null && runningFor != thread) {
                parked = trimmed
                return Result.Queued
            }
            if (runtime.steer(trimmed, byDecision)) return Result.Steered
        }
        showing?.let { (shown, screen) ->
            if (shown == thread && screen.send(trimmed)) return Result.Started
        }
        if (ready()) {
            startHeadless(thread, trimmed, byDecision)
            return Result.Started
        }
        return Result.HandedOver(trimmed)
    }

    /** Sends the text that waited for a run elsewhere, if any; for when a run ends. */
    fun sendParked(): Result? {
        val text = parked ?: return null
        parked = null
        return send(text)
    }

    /** The assistant's thread as saved, without anything a run going on here has drawn since. */
    suspend fun savedThread(): List<ChatMessage> = load(thread())

    /** The assistant's thread as it stands: the run going on here, else what is saved. */
    suspend fun history(): List<ChatMessage> = drawn ?: savedThread()

    /** A chat screen in front, on the assistant's thread. */
    fun interface Screen {
        /** Hands [text] to the agent there; false when this screen cannot right now. */
        fun send(text: String): Boolean
    }

    private fun newThread(): Boolean {
        if (runtime.isRunning || headless) return false
        // The screen shows the thread that just became an ordinary conversation.
        showing = null
        freshThread()
        writes.incrementAndGet()
        return true
    }

    /**
     * Starts a run on [thread] with no screen in front for it, as the
     * bubble's runs go; the control endpoint starts one on any conversation
     * this way. The screen showing the thread draws it when it comes.
     */
    internal fun startHeadless(thread: String, text: String, byDecision: Boolean = false) {
        headless = true
        contextElsewhere = true
        scope.launch {
            try {
                val history = ChatTranscript.toAgentMessages(load(thread))
                if (!runtime.start(history, userMessage(text), thread, store.transcript(thread), byDecision)) {
                    // A run began in the meantime, on a screen or elsewhere: it gets the text when it can.
                    if (runtime.snapshot.value?.sessionId != thread || !runtime.steer(text)) parked = text
                    return@launch
                }
                draw(thread)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                parked = text
            } finally {
                headless = false
                drawn = null
            }
        }
    }

    private suspend fun draw(thread: String) {
        val list = load(thread)
        var nextId = (list.maxOfOrNull { it.id } ?: 0L) + 1
        val renderer = AgentRunRenderer(labels)
        // A short run is written once, at its end; a long one every so often.
        var savedAt = System.currentTimeMillis()
        // A screen that was already there and left the start of this run to
        // the host does not take it over by merely being there; one that
        // appears while the run goes does.
        val screenWasThere = showing?.first == thread
        runtime.snapshot.collect { snapshot ->
            if (snapshot == null || snapshot.sessionId != thread) return@collect
            val change = renderer.render(list, snapshot, promptAlreadyListed = false, endedUnseen = true, nextId = { nextId++ })
            if (change.finished) {
                finishRun(list, change.failure) { nextId++ }
                persist(thread, list, name = true)
                runtime.markResultTaken(snapshot)
                currentCoroutineContext().cancel()
            } else {
                drawn = list.toList()
                val now = System.currentTimeMillis()
                if (now - savedAt > SAVE_EVERY_MS) {
                    savedAt = now
                    persist(thread, list, name = false)
                }
                // A screen took the thread over: from here it draws the run and saves it.
                if (!screenWasThere && showing?.first == thread) currentCoroutineContext().cancel()
            }
        }
    }

    /** The run gave up as a whole: said on its last reply, or as a line of its own. */
    private fun finishRun(list: MutableList<ChatMessage>, failure: String?, nextId: () -> Long) {
        if (failure == null) return
        val note = labels.failed(failure)
        val lastReply = list.indexOfLast { it is ChatMessage.AiMessage }
        val lastPrompt = list.indexOfLast { it is ChatMessage.UserMessage }
        val reply = list.getOrNull(lastReply) as? ChatMessage.AiMessage
        if (reply != null && lastReply > lastPrompt && reply.status == null) {
            list[lastReply] = reply.copy(status = note)
        } else {
            list += ChatMessage.AiMessage(id = nextId(), text = "", status = note)
        }
    }

    private suspend fun load(thread: String): MutableList<ChatMessage> =
        withContext(ConversationStore.ioDispatcher) { store.load(thread) }

    /** Writes the thread as it stands; a run ending meanwhile does not cut the write short. */
    private suspend fun persist(thread: String, list: List<ChatMessage>, name: Boolean) {
        val snapshot = list.toList()
        unsaved = withContext(NonCancellable + ConversationStore.ioDispatcher) {
            try {
                store.save(thread, snapshot)
                if (name) store.name(thread, threadTitle)
                writes.incrementAndGet()
                false
            } catch (e: Exception) {
                true
            }
        }
    }
}

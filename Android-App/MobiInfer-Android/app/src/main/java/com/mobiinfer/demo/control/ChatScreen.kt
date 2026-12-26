package com.mobiinfer.demo.control

/**
 * What the control endpoint may ask of the chat screen, and make it do.
 * Implemented by the screen, for what only it knows: which conversation it
 * shows, what is being written there, and the state of its own panels.
 * Everything in it is called on the main thread.
 */
internal interface ChatScreen {
    fun snapshot(): ScreenState

    /** Says [text] as the user typing it would; false when the screen cannot take it right now. */
    fun send(text: String): Boolean

    /** Stops the turn and the run that are going, as the screen's Stop does. */
    fun cancel()

    fun openConversation(id: String)

    fun newConversation()

    /** Puts [text] in the composer without sending it. */
    fun setDraft(text: String)
}

/** The chat screen as it stands. */
internal data class ScreenState(
    val resumed: Boolean,
    val conversation: String?,
    val busy: Boolean,
    val generating: Boolean,
    val agentRunning: Boolean,
    val draft: String?,
    val messageCount: Int,
    /** The text of the reply being written, while one is. */
    val streaming: String?,
    val shade: Boolean,
    val drawer: Boolean,
    val stage: Boolean,
    val stagePanel: String?,
)

/** What a caller asked the screen to do when it could not do it at once. */
internal sealed class ScreenCommand(val atMs: Long) {
    class Open(val conversation: String, atMs: Long) : ScreenCommand(atMs)
    class Send(val text: String, atMs: Long) : ScreenCommand(atMs)
    class NewChat(atMs: Long) : ScreenCommand(atMs)
}

/**
 * The screen's queue of commands. A command is handed over when the screen
 * can take it, and one that opens a conversation is never followed by another
 * in the same pass, since a conversation takes a moment to load and what
 * follows it is meant for the one it opened. What is not taken in time is
 * dropped, so a command never waits for a screen that will not come.
 */
internal class CommandQueue(private val maxAgeMs: Long = MAX_AGE_MS, private val capacity: Int = CAPACITY) {
    private val lock = Any()
    private val queue = ArrayDeque<ScreenCommand>()

    val size: Int
        get() = synchronized(lock) { queue.size }

    fun offer(command: ScreenCommand): Boolean = synchronized(lock) {
        if (queue.size >= capacity) false else {
            queue.addLast(command)
            true
        }
    }

    /** Hands [run] what is queued, in order, each after [ready] says the screen is free for it; returns how many were taken. */
    fun drain(now: Long, ready: () -> Boolean, run: (ScreenCommand) -> Unit): Int {
        var taken = 0
        while (true) {
            val next = synchronized(lock) { nextLive(now) } ?: return taken
            if (taken > 0 && !ready()) return taken
            synchronized(lock) { queue.removeFirst() }
            run(next)
            taken++
        }
    }

    /** The first command that has not waited too long, dropping those that have; null when none is left. */
    private fun nextLive(now: Long): ScreenCommand? {
        while (true) {
            val head = queue.firstOrNull() ?: return null
            if (now - head.atMs <= maxAgeMs) return head
            queue.removeFirst()
        }
    }

    fun clear() = synchronized(lock) { queue.clear() }

    companion object {
        const val MAX_AGE_MS = 60_000L
        const val CAPACITY = 32
    }
}

internal object ScreenCommands {
    val queue = CommandQueue()
}

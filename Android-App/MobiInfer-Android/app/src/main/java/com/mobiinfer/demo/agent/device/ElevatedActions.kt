package com.mobiinfer.demo.agent.device

import com.mobiinfer.demo.agent.ContentBlock

/** What the agent may read and change of the phone's system, behind a seam the JVM tests can stand in for. */
interface SystemActions {
    /** One setting's value; null when it is not set. [namespace] is system, secure or global. */
    fun get(namespace: String, key: String): String?

    /** Sets one setting, or clears it when [value] is null. Returns what was done. */
    fun put(namespace: String, key: String, value: String?): String

    /** The phone's log, as much of it as Android lets this app read. */
    fun log(): String
}

/** Operating what is on screen through the accessibility service. */
interface ScreenActions {
    /** A picture of the screen, small enough for the model to look at; null when none could be taken. */
    suspend fun screenshot(): ContentBlock.Image?

    /** The root of the window in front, or null when nothing can be read. */
    suspend fun root(): UiNode?

    /** What is on screen, as a few lines the model can read. */
    suspend fun tree(): String

    /** Taps a node; returns what was tapped, for the model. */
    suspend fun click(node: UiNode): String

    suspend fun tap(x: Int, y: Int): String

    suspend fun type(text: String): String

    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, milliseconds: Int): String

    /** One of back, home and recents. Returns what was done. */
    suspend fun action(name: String): String
}

enum class ShellState { READY, NO_PERMISSION, NOT_RUNNING, NOT_INSTALLED }

class ShellOutput(val text: String, val exitCode: Int)

/** A shell on the phone: Shizuku's, in the app. */
interface ShellActions {
    fun state(): ShellState

    /** Runs [command] and returns what it printed; throws when the shell is not there. */
    fun run(command: String, timeoutMillis: Long): ShellOutput

    /** A picture of the whole screen as a PNG, through the shell; null when the shell cannot take one. */
    fun screenshot(): ByteArray?
}

/**
 * The mark that stays on screen while the agent operates the phone, with a
 * way to stop it at once. A tool that controls the phone wraps its work in
 * [whileControlling]; the mark is up from the first to the last of them.
 */
abstract class ControlBanner {

    private var active = 0

    /** True when the mark can be put on screen; the tools that need it refuse when it cannot. */
    abstract val available: Boolean

    protected abstract fun show()

    protected abstract fun hide()

    suspend fun <T> whileControlling(work: suspend () -> T): T {
        enter()
        return try {
            work()
        } finally {
            leave()
        }
    }

    @Synchronized
    private fun enter() {
        if (active++ == 0) show()
    }

    @Synchronized
    private fun leave() {
        if (active > 0 && --active == 0) hide()
    }
}

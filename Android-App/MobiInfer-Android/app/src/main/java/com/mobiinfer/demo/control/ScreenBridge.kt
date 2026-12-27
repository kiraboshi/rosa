package com.mobiinfer.demo.control

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import com.mobiinfer.demo.MainActivity
import com.mobiinfer.demo.ModelManagerActivity
import com.mobiinfer.demo.TtsActivity
import com.mobiinfer.demo.agent.device.AgentAccessActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Which of the app's screens is in front, for the view trees and the taps that need the Activity itself. */
internal object ActivityTracker : Application.ActivityLifecycleCallbacks {
    @Volatile
    var resumed: Activity? = null
        private set

    fun install(app: Application) {
        app.registerActivityLifecycleCallbacks(this)
    }

    override fun onActivityResumed(activity: Activity) {
        AppTimeline.note(AppTimeline.Kind.resumed)
        resumed = activity
    }

    override fun onActivityPaused(activity: Activity) {
        AppTimeline.note(AppTimeline.Kind.paused)
        if (resumed === activity) resumed = null
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: android.os.Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: android.os.Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}

/**
 * The way from the control endpoint to the app's screens: the chat screen
 * while it is started, and the screens it can bring to front. A conversation
 * is never named in an Intent, since `MainActivity` is exported: what is
 * meant for the screen waits in [ScreenCommands] until the screen drains it.
 */
internal object ScreenBridge {

    @Volatile
    private var live: Pair<ChatScreen, Activity>? = null

    /** The chat screen while it is started. Its functions are called on the main thread. */
    val screen: ChatScreen?
        get() = live?.first

    fun attach(screen: ChatScreen, activity: Activity) {
        live = screen to activity
    }

    fun detach(screen: ChatScreen) {
        if (live?.first === screen) live = null
    }

    /**
     * Says [text] in [conversation] as the user typing it would. The screen
     * takes it when it shows that conversation; otherwise the screen is asked
     * for, with the conversation to open and the text to send, and true is
     * returned to say so.
     */
    suspend fun send(context: Context, conversation: String, text: String): Boolean {
        val here = live
        if (here != null) {
            val taken = withContext(Dispatchers.Main) {
                here.first.snapshot().let { it.resumed && it.conversation == conversation } && here.first.send(text)
            }
            if (taken) return false
        }
        val now = System.currentTimeMillis()
        ScreenCommands.queue.offer(ScreenCommand.Open(conversation, now))
        ScreenCommands.queue.offer(ScreenCommand.Send(text, now))
        bringChat(context)
        return true
    }

    /** Asks for [conversation] on the chat screen, bringing it to front for that. */
    fun openConversation(context: Context, conversation: String) {
        ScreenCommands.queue.offer(ScreenCommand.Open(conversation, System.currentTimeMillis()))
        bringChat(context)
    }

    /** Brings one of the app's screens to front: `chat`, which may be asked for a conversation, `settings`, `access` or `tts`. */
    fun open(context: Context, screen: String, conversation: String?) {
        when (screen.lowercase()) {
            "chat" -> {
                conversation?.let { openConversation(context, it) } ?: bringChat(context)
            }
            "settings" -> context.startActivity(Intent(context, ModelManagerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            "access" -> context.startActivity(Intent(context, AgentAccessActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            "tts" -> context.startActivity(Intent(context, TtsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            else -> throw Fault(404, "no_such_screen", "The screens are chat, settings, access and tts.")
        }
    }

    fun bringChat(context: Context) {
        context.startActivity(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
    }
}

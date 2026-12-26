package com.mobiinfer.demo.control

import android.content.Context
import android.content.SharedPreferences
import com.mobiinfer.demo.ConversationStore
import com.mobiinfer.demo.LlamaEngine
import com.mobiinfer.demo.ModelPrefsStore
import com.mobiinfer.demo.agent.AgentRuntimeProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What every part of the world has: the app, its preferences, the threads things run on, and the busy test. */
internal abstract class ControlPart(protected val context: Context, protected val audit: ControlAudit) {
    protected val app: Context
        get() = context.applicationContext

    protected val prefs: SharedPreferences
        get() = ModelPrefsStore.prefs(app)

    /** Runs [block] off the main thread: everything that reads or writes the app's files. */
    protected suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

    /** Runs [block] on the main thread: everything that touches a view. */
    protected suspend fun <T> main(block: () -> T): T = withContext(Dispatchers.Main) { block() }

    /**
     * True while a turn or a run is going. The engine would take a second
     * prompt between an agent's steps, and unload under the first, so this is
     * what every change to the model asks first.
     */
    protected suspend fun busy(): Boolean {
        if (AgentRuntimeProvider.peek()?.isRunning == true) return true
        if (LlamaEngine.getInstanceOrNull()?.decodeMeter?.reading()?.active == true) return true
        return main { ScreenBridge.screen?.snapshot()?.busy == true }
    }

    protected suspend fun refuseBusy(what: String) {
        if (busy()) throw Fault(409, "busy", "A turn or a run is going. Stop it with POST /v1/stop, or wait for it, before $what.")
    }

    protected fun checked(id: String): String {
        if (!ConversationStore.isValidConversationId(id)) throw Fault(400, "invalid_id", "That is not the name of a conversation.")
        return id
    }
}

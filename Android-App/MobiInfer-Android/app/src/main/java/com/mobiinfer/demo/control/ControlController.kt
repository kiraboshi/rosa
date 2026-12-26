package com.mobiinfer.demo.control

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.mobiinfer.demo.ModelPrefsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Starts and stops the control endpoint, and says how it stands. Off until
 * the user switches it on in Settings; on, it listens on the phone itself
 * with the token made for it, and comes back with the process. Nothing here
 * reaches a network, and nothing starts the model engine or the agent: the
 * world is asked of the app only by a route.
 */
internal object ControlController {

    data class Info(
        val running: Boolean = false,
        val port: Int = 0,
        val bindHost: String = ControlSettings.BIND_HOST,
        /** The end of the token, to tell two apart; no part of one that opens anything. */
        val tokenHint: String = "",
    )

    private val _info = MutableStateFlow(Info())
    val info: StateFlow<Info> = _info.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var server: ControlServer? = null
    private var world: AppWorld? = null

    /** Taken before a listener is bound and given back after, so two starts do not race for the port. */
    @Volatile
    private var starting = false

    val isRunning: Boolean
        get() = _info.value.running

    val handled: Long
        get() = server?.handled?.get() ?: 0L

    val refused: Long
        get() = server?.refused?.get() ?: 0L

    val wrongTokensLately: Int
        get() = server?.wrongTokensLately ?: 0

    /** Streams being written right now. */
    val streams: Int
        get() = server?.streaming?.get() ?: 0

    /** Starts the endpoint if it is switched on, as after the process came back. Never throws. */
    fun restore(context: Context) {
        val app = context.applicationContext
        if (!ControlSettings.isEnabled(prefs(app))) return
        scope.launch {
            start(app)?.let { Log.w(TAG, "The control endpoint did not come back: $it") }
        }
    }

    /**
     * Binds the listener with the token made for it. Returns what went wrong,
     * or null when it listens.
     */
    suspend fun start(context: Context): String? {
        val app = context.applicationContext
        val preferences = prefs(app)
        synchronized(lock) {
            if (server?.isRunning == true || starting) return null
            starting = true
        }
        try {
            return bind(app, preferences)
        } finally {
            starting = false
        }
    }

    private suspend fun bind(app: Context, preferences: SharedPreferences): String? {
        val token = ControlSettings.token(preferences) ?: ControlToken.generate().also { ControlSettings.setToken(preferences, it) }
        val port = ControlSettings.port(preferences)
        val audit = ControlAudit(app)
        val made = AppWorld(app, audit)
        val listener = ControlServer(
            bindHost = ControlSettings.BIND_HOST,
            requestedPort = port,
            token = { ControlSettings.token(preferences) },
            backend = ControlRoutes(made, audit) { made.probe },
            onEvent = { event, detail ->
                when (event) {
                    "denied", "denied_host" -> audit.denied(event, detail)
                    "request_failed", "failed" -> audit.change("fault", "of" to detail.take(300))
                }
                if (event != "denied") Log.i(TAG, "control endpoint: $event ${detail.take(120)}")
            },
        )
        val bound = try {
            withContext(Dispatchers.IO) { listener.start() }
        } catch (e: IOException) {
            audit.change("failed", "why" to "bind", "port" to port)
            return "Port $port could not be used: ${e.message ?: "it is taken"}"
        }
        synchronized(lock) {
            server = listener
            world = made
        }
        _info.value = Info(running = true, port = bound, bindHost = ControlSettings.BIND_HOST, tokenHint = ControlToken.hint(token))
        audit.change("on", "port" to bound)
        withContext(Dispatchers.Main) { ControlForegroundService.start(app, bound) }
        return null
    }

    /** Stops the listener. Safe from the main thread: the sockets are closed off it. */
    suspend fun stop(context: Context) {
        val app = context.applicationContext
        val (old, hadWorld) = synchronized(lock) {
            val gone = server to world
            server = null
            world = null
            gone
        }
        hadWorld?.close()
        if (old != null) withContext(Dispatchers.IO) { old.close() }
        val was = _info.value.running
        _info.value = Info()
        if (was) ControlAudit(app).change("off")
        ControlForegroundService.stop(app)
    }

    /** Stops a moment from now, so the request that asked for it is answered first. */
    fun stopLater(context: Context, delayMs: Long = 400L) {
        val app = context.applicationContext
        scope.launch {
            delay(delayMs)
            stop(app)
        }
    }

    /** As the switch in Settings: remembered, and done. Returns what went wrong, or null. */
    suspend fun setEnabled(context: Context, enabled: Boolean): String? {
        val app = context.applicationContext
        ControlSettings.setEnabled(prefs(app), enabled)
        if (!enabled) {
            stop(app)
            return null
        }
        val problem = start(app)
        // What could not be started is not left switched on, to fail again at every start of the app.
        if (problem != null) ControlSettings.setEnabled(prefs(app), false)
        return problem
    }

    /** Stops and starts, for a port changed while on. */
    suspend fun restart(context: Context): String? {
        val app = context.applicationContext
        if (!isRunning) return null
        stop(app)
        ControlSettings.setEnabled(prefs(app), true)
        return start(app)
    }

    /** Makes a new token; whoever held the old one is a caller without one from now on. */
    fun rotateToken(context: Context): String {
        val preferences = prefs(context.applicationContext)
        val token = ControlToken.generate()
        ControlSettings.setToken(preferences, token)
        _info.value = _info.value.copy(tokenHint = ControlToken.hint(token))
        return token
    }

    private fun prefs(context: Context): SharedPreferences = ModelPrefsStore.prefs(context)

    private const val TAG = "ControlEndpoint"
}

package com.mobiinfer.demo.control

import android.content.SharedPreferences
import com.mobiinfer.demo.ModelPrefsStore

/**
 * Whether the control endpoint listens, on which port, and with which token.
 * Kept in the app's own preferences, which are left out of every backup, so
 * the token never leaves the phone that way.
 */
internal object ControlSettings {

    const val DEFAULT_PORT = 8765

    /** Only ever the phone itself: nothing is built that opens the endpoint to a network. */
    const val BIND_HOST = "127.0.0.1"

    private const val KEY_ENABLED = "control_enabled"
    private const val KEY_PORT = "control_port"
    private const val KEY_TOKEN = "control_token"

    /** Why a port cannot be the control endpoint's. */
    enum class PortProblem { RANGE, LOCAL_API, IMAGE_API }

    data class Snapshot(val enabled: Boolean, val port: Int, val token: String?)

    fun from(prefs: SharedPreferences): Snapshot = Snapshot(
        enabled = isEnabled(prefs),
        port = port(prefs),
        token = token(prefs),
    )

    fun isEnabled(prefs: SharedPreferences): Boolean = prefs.getBoolean(KEY_ENABLED, false)

    fun setEnabled(prefs: SharedPreferences, enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    /** The port set, when it can be used; otherwise the default. */
    fun port(prefs: SharedPreferences): Int {
        val stored = prefs.getInt(KEY_PORT, DEFAULT_PORT)
        return if (problem(stored, -1, -1) == null) stored else DEFAULT_PORT
    }

    /** Null when [candidate] can be the control endpoint's port, else why it cannot. */
    fun problem(candidate: Int, localApiPort: Int, imageApiPort: Int): PortProblem? = when {
        !ModelPrefsStore.isValidLocalApiPort(candidate) -> PortProblem.RANGE
        candidate == localApiPort -> PortProblem.LOCAL_API
        candidate == imageApiPort -> PortProblem.IMAGE_API
        else -> null
    }

    fun setPort(prefs: SharedPreferences, port: Int): Boolean {
        if (!ModelPrefsStore.isValidLocalApiPort(port)) return false
        prefs.edit().putInt(KEY_PORT, port).apply()
        return true
    }

    /** The token, or null while there is none that could be used. */
    fun token(prefs: SharedPreferences): String? = prefs.getString(KEY_TOKEN, null)?.takeIf { ControlToken.valid(it) }

    fun setToken(prefs: SharedPreferences, token: String?) {
        val edit = prefs.edit()
        if (token == null) edit.remove(KEY_TOKEN) else edit.putString(KEY_TOKEN, token)
        edit.apply()
    }
}

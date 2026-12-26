package com.mobiinfer.demo.agent.extend

import com.mobiinfer.demo.agent.device.Capability
import com.mobiinfer.demo.agent.device.CapabilityRefused

/** A tool a plugin's script registered with `mobi.registerTool`. */
class ScriptTool(val name: String, val description: String, val parameters: String)

/**
 * What a plugin's script may call back into while it runs: the device
 * bridge. Each call passes the capability guard, so the user is asked
 * exactly as if a built-in tool had done it.
 */
interface PluginBridge {
    /** What the plugin declared; the script is only shown the calls these allow. */
    val capabilities: Set<Capability>

    /** The secrets the plugin declared by name; a script never sees their values. */
    val secrets: List<String> get() = emptyList()

    /** `mobi.device.<module>.<method>(args)`: one call of the native tool behind it. */
    suspend fun device(module: String, method: String, args: Map<String, Any?>): Any?

    /** `mobi.android.<operation>(args)`: one call on Android's own classes. */
    suspend fun android(operation: String, args: Map<String, Any?>): Any?

    /** `mobi.http.request(request)`: one request the app makes for the script, with the secrets it was granted filled in. */
    suspend fun http(request: Map<String, Any?>): Any? =
        throw CapabilityRefused("This plugin has no way to make requests")

    /** A line the script printed. */
    fun log(text: String)

    /** Forgets what the script kept through the bridge. */
    fun reset()
}

/** One plugin's script, running in an engine of its own. */
interface ScriptEngine : AutoCloseable {
    /** Runs [code]; each tool it registers comes back through [register] as it runs. */
    suspend fun load(code: String, register: (ScriptTool) -> Unit)

    /** Calls the tool [name] with [arguments] as JSON text; returns what it returned as JSON text. */
    suspend fun call(name: String, arguments: String): String

    override fun close()
}

interface ScriptEngines {
    /** A fresh engine for one plugin, whose script may call [bridge]. */
    fun create(bridge: PluginBridge): ScriptEngine
}

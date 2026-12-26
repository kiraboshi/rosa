package com.mobiinfer.demo.agent.extend

import com.mobiinfer.demo.agent.AgentArgs
import com.mobiinfer.demo.agent.AgentTool
import com.mobiinfer.demo.agent.ToolCallContext
import com.mobiinfer.demo.agent.device.Capability
import com.mobiinfer.demo.agent.device.CapabilityGuard
import com.mobiinfer.demo.agent.device.CapabilityRefused

/**
 * The device bridge as one plugin sees it: only what the plugin declared in
 * its manifest, and each call still passing [guard] as a built-in tool would.
 * [tools] are the app's own; [root] is the app itself, handle 0 of
 * `mobi.android`.
 */
class PluginDeviceBridge(
    private val plugin: PluginManifest,
    private val tools: () -> List<AgentTool>,
    private val guard: CapabilityGuard,
    private val printer: (String) -> Unit,
    root: Any?,
    /** Makes a request for the plugin with its secrets filled in; null where this build has no way to. */
    private val http: (suspend (Map<String, Any?>) -> Any?)? = null,
) : PluginBridge {

    override val capabilities: Set<Capability> = plugin.capabilities
    override val secrets: List<String> get() = plugin.secrets
    private val reflector = Reflector(root)

    override suspend fun device(module: String, method: String, args: Map<String, Any?>): Any? {
        val entry = DeviceBridge.find(module, method) ?: throw IllegalArgumentException(
            "There is no mobi.device.$module.$method. This plugin may call: " +
                DeviceBridge.describeFor(capabilities).ifEmpty { "nothing on the device; it declared no capability" },
        )
        if (entry.capability !in capabilities) {
            throw CapabilityRefused(
                "The plugin \"${plugin.name}\" did not declare \"${entry.capability.name.lowercase()}\", " +
                    "so it may not call mobi.device.$module.$method. update_plugin can give it that capability; " +
                    "tell the user why it is needed.",
            )
        }
        val tool = tools().firstOrNull { it.name == entry.tool } ?: throw IllegalStateException("The tool ${entry.tool} is not on offer right now")
        // Only text crosses back to a script; a picture is for the model.
        return tool.execute(ToolCallContext("plugin", AgentArgs(args), {})).text
    }

    override suspend fun android(operation: String, args: Map<String, Any?>): Any? {
        if (Capability.REFLECTION !in capabilities) {
            throw CapabilityRefused(
                "The plugin \"${plugin.name}\" did not declare \"reflection\", so it may not call mobi.android. " +
                    "update_plugin can give it that capability; tell the user why it is needed.",
            )
        }
        guard.require(Capability.REFLECTION)
        val list = args["args"] as? List<*> ?: emptyList<Any?>()
        return when (operation) {
            "construct" -> reflector.construct(string(args, "class"), list)
            "call_static" -> reflector.callStatic(string(args, "class"), string(args, "method"), list)
            "call" -> reflector.callOn(handle(args), string(args, "method"), list)
            "field" -> reflector.field(args["handle"]?.let { handle(args) }, args["class"]?.let { it as? String }, string(args, "name"))
            "release" -> reflector.release(handle(args))
            else -> throw IllegalArgumentException("mobi.android has no \"$operation\"; it has construct, call, field and release")
        }
    }

    override suspend fun http(request: Map<String, Any?>): Any? {
        if (Capability.HTTP !in capabilities) {
            throw CapabilityRefused(
                "The plugin \"${plugin.name}\" did not declare \"http\", so it may not call mobi.http. " +
                    "update_plugin can give it that capability; tell the user why it is needed.",
            )
        }
        val send = http ?: throw IllegalStateException("This build makes no requests for plugins")
        // Before anything is read from the store, and before the user is asked anything: each secret the request
        // names is one the plugin declared.
        for (name in PluginHttp.secretNames(request)) {
            if (name !in plugin.secrets) {
                throw CapabilityRefused(
                    "The plugin \"${plugin.name}\" did not declare the secret \"$name\", so it may not use it. " +
                        "update_plugin can add it to the plugin's secrets; tell the user why it is needed.",
                )
            }
        }
        guard.require(Capability.HTTP)
        return send(request)
    }

    override fun log(text: String) = printer(text)

    override fun reset() = reflector.releaseAll()

    private fun string(args: Map<String, Any?>, key: String): String =
        args[key] as? String ?: throw IllegalArgumentException("Give \"$key\" as a string")

    private fun handle(args: Map<String, Any?>): Int =
        (args["handle"] as? Number)?.toInt() ?: throw IllegalArgumentException("Give \"handle\" as the number an earlier call returned")
}

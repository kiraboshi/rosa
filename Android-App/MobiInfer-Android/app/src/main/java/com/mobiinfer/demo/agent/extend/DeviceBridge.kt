package com.mobiinfer.demo.agent.extend

import com.mobiinfer.demo.agent.AgentArgs
import com.mobiinfer.demo.agent.AgentTool
import com.mobiinfer.demo.agent.ToolCallContext
import com.mobiinfer.demo.agent.device.Capability

/**
 * One way across the curated bridge: `mobi.device.<module>.<method>(args)`
 * runs the native tool [tool], which needs [capability]. The plugin's
 * manifest has to declare that capability, and the tool itself asks the user
 * as it always does.
 */
class BridgeMethod(val module: String, val method: String, val tool: String, val capability: Capability)

/** The typed side of the device bridge: the app's own tools, under short names for scripts. */
object DeviceBridge {

    val METHODS: List<BridgeMethod> = listOf(
        BridgeMethod("intents", "open_app", "open_app", Capability.APPS),
        BridgeMethod("intents", "open_url", "open_url", Capability.APPS),
        BridgeMethod("intents", "share", "share", Capability.APPS),
        BridgeMethod("notifications", "post", "notify", Capability.ALERTS),
        BridgeMethod("clipboard", "get", "clipboard_get", Capability.CLIPBOARD),
        BridgeMethod("clipboard", "set", "clipboard_set", Capability.CLIPBOARD),
        BridgeMethod("feedback", "vibrate", "vibrate", Capability.FEEDBACK),
        BridgeMethod("feedback", "torch", "flashlight", Capability.FLASHLIGHT),
        BridgeMethod("feedback", "device_info", "get_device_info", Capability.FEEDBACK),
        BridgeMethod("user", "ask", "ask_user", Capability.FEEDBACK),
        BridgeMethod("speech", "say", "speak", Capability.SPEECH),
        BridgeMethod("speech", "listen", "listen", Capability.MICROPHONE),
        BridgeMethod("camera", "take_photo", "take_photo", Capability.CAMERA),
        BridgeMethod("location", "get", "get_location", Capability.LOCATION),
        BridgeMethod("contacts", "find", "find_contact", Capability.CONTACTS),
        BridgeMethod("calendar", "list", "calendar_list", Capability.CALENDAR),
        BridgeMethod("calendar", "add", "calendar_add", Capability.CALENDAR),
        BridgeMethod("messages", "send_sms", "send_sms", Capability.MESSAGES),
        BridgeMethod("files", "list", "list_files", Capability.FILES),
        BridgeMethod("files", "read", "read_file", Capability.FILES),
        BridgeMethod("files", "write", "write_file", Capability.FILES),
        BridgeMethod("alarms", "set_alarm", "set_alarm", Capability.ALARMS),
        BridgeMethod("alarms", "start_timer", "start_timer", Capability.ALARMS),
        BridgeMethod("settings", "get", "settings_get", Capability.SETTINGS),
        BridgeMethod("settings", "put", "settings_put", Capability.SETTINGS),
        BridgeMethod("logs", "read", "read_logs", Capability.LOGS),
        BridgeMethod("screen", "tree", "ui_tree", Capability.ACCESSIBILITY),
        BridgeMethod("screen", "click", "ui_click", Capability.ACCESSIBILITY),
        BridgeMethod("screen", "type", "ui_type", Capability.ACCESSIBILITY),
        BridgeMethod("screen", "swipe", "ui_swipe", Capability.ACCESSIBILITY),
        BridgeMethod("screen", "action", "ui_action", Capability.ACCESSIBILITY),
        BridgeMethod("screen", "capture", "screenshot", Capability.SCREEN),
        BridgeMethod("shell", "run", "shell_exec", Capability.SHELL),
    )

    fun find(module: String, method: String): BridgeMethod? = METHODS.firstOrNull { it.module == module && it.method == method }

    /** The calls there are, in one line for a message, such as `intents.open_app, files.read`. */
    fun describe(capabilities: Set<Capability>? = null): String = METHODS
        .filter { capabilities == null || it.capability in capabilities }
        .joinToString(", ") { "${it.module}.${it.method}" }

    /** The calls a script may make after [declared], one line a module, each with the capabilities its calls need. */
    fun describeFor(declared: Set<Capability>): String {
        val modules = METHODS.filter { it.capability in declared }.groupBy { it.module }
        if (modules.isEmpty()) return "(none: the plugin declared no capability)"
        return modules.entries.joinToString("\n") { (module, calls) ->
            val needed = calls.map { it.capability.name.lowercase() }.distinct().sorted()
            "- $module (${needed.joinToString(", ")}): ${calls.joinToString(", ") { it.method }}"
        }
    }
}

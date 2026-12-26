package com.mobiinfer.demo.agent.device

import android.Manifest

/**
 * Which of the agent's further-reaching tools are on offer. One whose way in
 * is not there is left out until it is: the model's context is small, and a
 * tool that can only say "switch this on first" is better said in one line
 * of the prompt than offered as something to try.
 */
class ToolOffer(
    private val controlService: () -> Boolean,
    private val shellInstalled: () -> Boolean,
    private val shellReady: () -> Boolean,
    private val granted: (permission: String) -> Boolean,
) {
    /** True when the tool [name] is on offer right now; a tool that needs nothing special always is. */
    fun offered(name: String): Boolean = when (name) {
        in SCREEN_CONTROL -> controlService()
        "screenshot" -> controlService() || shellReady()
        "shell_exec" -> shellInstalled()
        "settings_get", "settings_put" -> granted(Manifest.permission.WRITE_SECURE_SETTINGS)
        else -> true
    }

    /** What is left out, in a line for the model; null when nothing is. */
    fun locked(): String? {
        val missing = listOf(
            "the screen (reading it, tapping in it, taking pictures of it)" to
                (!offered("screenshot") || SCREEN_CONTROL.any { !offered(it) }),
            "shell commands (which need Shizuku)" to !offered("shell_exec"),
            "the phone's system settings" to !offered("settings_get"),
            "the phone's system log (the app's own log is readable as it is)" to !granted(Manifest.permission.READ_LOGS),
        ).filter { it.second }.map { it.first }
        if (missing.isEmpty()) return null
        return "Not on offer until the user switches them on, on the app's Permissions & access screen: " +
            missing.joinToString(", ") + ". If a task needs one of these, call request_access: it asks the user and opens the way in. " +
                "Do not look for another way in yourself."
    }

    companion object {
        val SCREEN_CONTROL: Set<String> = setOf("ui_tree", "ui_click", "ui_type", "ui_swipe", "ui_action")

        /** Every tool of ours that depends on what the phone has switched on. */
        val GUARDED: Set<String> = SCREEN_CONTROL + setOf("screenshot", "shell_exec", "settings_get", "settings_put")
    }
}

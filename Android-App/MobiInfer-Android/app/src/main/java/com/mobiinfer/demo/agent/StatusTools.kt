package com.mobiinfer.demo.agent

import java.util.Locale

/**
 * Tools about the agent itself: what it is running on, which model answers,
 * and the way in to what it is not allowed yet. Each was missing in the
 * chats of the first evening, where the agent guessed at what it was, could
 * not say why a shell was out of reach, and could not open the screen that
 * would let it in.
 */
internal class StatusTools(
    /** The engine's readings, as [com.mobiinfer.demo.monitor.EngineTelemetry] gives them mapped by `ControlJson.reading`. */
    private val status: suspend () -> Map<String, Any?>,
    private val route: () -> SelfKnowledge.Where,
    /** Switches the conversation's model; returns what came of it, in a line for the model. */
    private val setRoute: suspend (SelfKnowledge.Where) -> String,
    /** Opens the way in named by a kind, once the user has said yes; returns what happened. */
    private val openAccess: suspend (AccessKind) -> String,
    /** Shows the user what is about to be opened and waits for yes or no. */
    private val confirm: suspend (String, List<Pair<String, String>>) -> Boolean,
) {

    // Built outright, not with the helper below: what it keeps beside its text is for a panel that asks.
    private val modelStatus = AgentTool(
        name = "model_status",
        label = "Model status",
        description = "Says what the agent runs on right now: the model, its context and speed, the phone's free memory, " +
            "the KV cache, whether replies come from the phone or the online model, and the app's own version.",
        parameters = EMPTY,
        executionMode = ToolExecutionMode.PARALLEL,
    ) {
        // The lines are for the model; a panel that asks gets the same readings as data.
        val reading = status()
        AgentToolResult.text(ModelStatusText.format(reading), reading)
    }

    private val setModelRoute = tool(
        name = "set_model_route",
        label = "Switch model",
        description = "Switches this conversation between the phone's own model and the online model, from the next turn. " +
            "Going online sends the conversation off the phone, so the user may be asked.",
        parameters = """{"type":"object","properties":{"to":{"type":"string","enum":["phone","online"]}},"required":["to"],"additionalProperties":false}""",
        sequential = true,
    ) {
        // A word that names neither is not taken for one: a route is not switched by a slip.
        when (args.string("to").trim().lowercase()) {
            "online" -> setRoute(SelfKnowledge.Where.ONLINE)
            "phone" -> setRoute(SelfKnowledge.Where.PHONE)
            else -> "Nothing changed: \"to\" has to be \"online\" or \"phone\"."
        }
    }

    private val requestAccess = tool(
        name = "request_access",
        label = "Request access",
        description = "When a tool says the user has to allow something first, opens the exact screen or dialog for it, " +
            "after asking the user. Use it instead of telling the user where to go.",
        parameters = """{"type":"object","properties":{"for":{"type":"string","enum":[${AccessKind.NAMES.joinToString(",") { "\"$it\"" }}],""" +
            """"description":"The word the failing tool used, such as \"shizuku\" or \"accessibility\"."}},""" +
            """"required":["for"],"additionalProperties":false}""",
        sequential = true,
    ) {
        val kind = AccessKind.named(args.string("for"))
        val ok = confirm(
            "Let the agent open this?",
            listOf("It asks for" to kind.title, "What opens" to kind.opens, "To refuse" to "Close this without agreeing."),
        )
        if (!ok) "The user did not agree, so nothing was opened."
        else openAccess(kind)
    }

    val all: List<AgentTool> = listOf(modelStatus, setModelRoute, requestAccess)

    private fun tool(
        name: String,
        label: String,
        description: String,
        parameters: String,
        sequential: Boolean = false,
        run: suspend ToolCallContext.() -> String,
    ): AgentTool = AgentTool(
        name = name,
        label = label,
        description = description,
        parameters = parameters,
        executionMode = if (sequential) ToolExecutionMode.SEQUENTIAL else ToolExecutionMode.PARALLEL,
    ) {
        AgentToolResult.text(run().trim().ifEmpty { "Done." })
    }

    private companion object {
        const val EMPTY = """{"type":"object","properties":{},"required":[],"additionalProperties":false}"""
    }
}

/** What can stand in the agent's way, by the word a failing tool uses. */
enum class AccessKind(val title: String, val opens: String) {
    /** Shizuku's own question whether this app may use it; its app when it is not running. */
    SHIZUKU("Shell commands through Shizuku", "Shizuku's question whether this app may use it. If Shizuku is not running, the Shizuku app opens instead."),

    /** The phone's Accessibility settings, where the app's control service is switched on. */
    ACCESSIBILITY("Reading and operating the screen", "The phone's Accessibility settings, for the service \"MobiInfer Agent control\". Samsung may call it a restricted setting; the app's Permissions & access screen says how to allow that."),

    /** The app's own Permissions & access screen, where the adb-only grants are shown with their commands. */
    LOGS("The phone's system log", "The app's Permissions & access screen, where the grant for logs is shown with the command that gives it over adb."),

    /** The same screen, at the settings grant. */
    SETTINGS("The phone's system settings", "The app's Permissions & access screen, where the grant for settings is shown with the command that gives it over adb."),

    /** The phone's list of apps that may read notifications, where the agent's own listener is switched on. */
    NOTIFICATIONS("Reading notifications", "The phone's Notification access settings, for the app \"MobiInfer Agent notifications\"."),

    /** The same screen, for everything else: the camera, the microphone and the rest. */
    ACCESS("Anything else on Permissions & access", "The app's Permissions & access screen.");

    companion object {
        val NAMES = listOf("shizuku", "accessibility", "screen", "logs", "settings", "notifications", "access")

        /** The kind a tool named: [name] as the model writes it, its own word for the screen being one of them. */
        fun named(name: String): AccessKind = when (name.trim().lowercase()) {
            "shizuku", "shell" -> SHIZUKU
            "accessibility", "screen", "ui", "screenshot" -> ACCESSIBILITY
            "logs", "log" -> LOGS
            "settings" -> SETTINGS
            "notifications", "notification" -> NOTIFICATIONS
            else -> ACCESS
        }
    }
}

/** The engine's readings as a few lines the model can read and quote. */
internal object ModelStatusText {

    fun format(r: Map<String, Any?>): String {
        val lines = ArrayList<String>(8)
        val model = r["model"] as? Map<*, *>
        val state = (r["state"] as? Map<*, *>)?.get("name")?.toString()
        val decode = r["decode"] as? Map<*, *>
        val memory = r["memory"] as? Map<*, *>
        val moe = r["moe"] as? Map<*, *>
        val kv = r["kvStore"] as? Map<*, *>
        val online = r["online"] as? Map<*, *>
        val last = r["lastCall"] as? Map<*, *>
        if (model == null) {
            lines += "Model: none is loaded on the phone." + (state?.let { " The engine is $it." } ?: "")
        } else {
            val shown = listOfNotNull(model["name"]?.toString(), model["quant"]?.toString()?.takeIf { it.isNotBlank() && it != "unknown" })
                .joinToString(" ")
            val id = model["id"]?.toString()
            val named = when {
                shown.isEmpty() -> id ?: "none"
                id == null || id == shown -> shown
                else -> "$shown ($id)"
            }
            lines += "Model: $named" + (state?.let { ", $it" } ?: "") + (model["backend"]?.let { ", on the $it" } ?: "") + "."
            model["contextSize"]?.let { context ->
                // What the last call held: its whole prompt and what it wrote. Nothing is said until a call was made.
                val used = number(decode?.get("total"))?.let { it + (number(decode?.get("tokens")) ?: 0.0) }?.toLong()?.takeIf { it > 0 }
                lines += "Context: at most $context tokens" + (used?.let { ", $it in use in the last call" } ?: "") + "."
            }
        }
        val speed = decode?.let { number(it["tokensPerSecond"]) }
        if (speed != null && speed > 0.0) {
            lines += "Speed: ${one(speed)} tokens a second" + (decode?.let { d -> number(d["firstTokenMs"])?.let { ", first token after ${one(it / 1000)} s" } }.orEmpty()) + "."
        }
        val free = memory?.let { number(it["availableMb"]) }?.toLong()
        if (free != null) lines += "Memory: about " + (if (free < 1024) "$free MB" else "${one(free / 1024.0)} GB") + " free on the phone."
        if (moe != null && moe["ready"] == true) {
            val offloaded = number(moe["kvOffloadedBytes"])?.div(1024 * 1024)?.toLong()
            val trimmed = number(moe["kvTrimmedBytes"])?.div(1024 * 1024)?.toLong()
            val cache = when {
                offloaded != null && offloaded > 0 -> "$offloaded MB of it moved to flash"
                trimmed != null && trimmed > 0 -> "$trimmed MB of it trimmed"
                else -> "all of it in memory"
            }
            lines += "KV cache: $cache" + (moe["pressure"]?.let { "; pressure $it" } ?: "") + "." +
                (number(moe["hitRate"])?.let { " The NPU's expert window serves ${Math.round(it * 100)}% of lookups." } ?: "")
        }
        if (kv != null && (number(kv["entryCount"]) ?: 0.0) > 0.0) {
            val mb = number(kv["totalBytes"])?.div(1024 * 1024)?.toLong()
            lines += "KV snapshots on disk: ${kv["entryCount"]} of at most ${kv["maxEntries"]}" + (mb?.let { ", $it MB in all" } ?: "") + "."
        }
        lines += when (online?.get("route")?.toString()) {
            "online" -> "Answers now: the online model " + ((online["settings"] as? Map<*, *>)?.get("model") ?: "?") + "."
            else -> if (online == null) "Answers now: the phone's own model (no online model is set up)." else "Answers now: the phone's own model; an online model is saved for this app."
        }
        last?.let { c ->
            // The call log is the app's, not this conversation's, so it is named as such.
            val read = number(c["promptTokens"])?.toLong()
            val wrote = number(c["completionTokens"])?.toLong()
            lines += "Last call in the app: " + (if ((c["model"] as? Map<*, *>)?.get("kind") == "online") "the online model" else "the phone's model") +
                (if (read != null && wrote != null) " read $read tokens of context and wrote $wrote" else "") +
                (if (c["fellBack"] == true) "; it failed before its first token, and the phone's model answered instead" else if (c["ok"] == false) "; it failed" else "") + "."
        }
        r["phone"]?.let { lines += "Phone: $it." }
        r["app"]?.let { lines += "App: $it." }
        return lines.joinToString("\n")
    }

    /** A finite number, or null; a reading that is missing is not a zero. */
    private fun number(value: Any?): Double? = (value as? Number)?.toDouble()?.takeIf { it.isFinite() }

    /** One decimal, with a dot whatever the phone's language: this is for the model, not the screen. */
    private fun one(value: Double): String = String.format(Locale.US, "%.1f", value)
}

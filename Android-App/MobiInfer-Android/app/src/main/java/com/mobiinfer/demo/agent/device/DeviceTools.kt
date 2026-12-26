package com.mobiinfer.demo.agent.device

import com.mobiinfer.demo.agent.OpenQuestions
import com.mobiinfer.demo.agent.AgentJson
import com.mobiinfer.demo.agent.AgentTool
import com.mobiinfer.demo.agent.AgentToolResult
import com.mobiinfer.demo.agent.ToolCallContext
import com.mobiinfer.demo.agent.ToolExecutionMode
import java.net.URI

/** What the device tools can do on the phone. The app wires it to Android; tests fake it. */
interface DeviceActions {
    /** Opens the installed app that [query] names; says which one, or that there is none or several. */
    suspend fun openApp(query: String): String

    /** Opens [url] in the browser; [url] is already known to be http or https. */
    suspend fun openUrl(url: String): String

    /** Opens the share sheet with [text]; the user picks where it goes. */
    suspend fun share(text: String, subject: String?): String

    suspend fun setAlarm(hour: Int, minute: Int, message: String?): String

    suspend fun startTimer(seconds: Int, label: String?): String

    suspend fun notify(title: String, text: String): String

    suspend fun clipboardRead(): String

    suspend fun clipboardWrite(text: String): String

    suspend fun setTorch(on: Boolean): String

    suspend fun vibrate(milliseconds: Int): String

    suspend fun deviceInfo(): String
}

/**
 * Tools that act on the phone itself. Each one asks [CapabilityGuard] for its
 * capability first, so nothing runs that the user has not allowed, and each
 * keeps what it returns short enough for a small context.
 */
class DeviceTools(
    private val actions: DeviceActions,
    private val guard: CapabilityGuard,
    val workspace: Workspace,
    /** Where the question stays open while it is asked; null leaves it to the screen alone. */
    private val questions: OpenQuestions? = null,
) {
    private val openApp = tool(
        name = "open_app",
        description = "Opens an installed app. When several match, they are listed so you can ask which one is meant.",
        schema = mapOf("app" to arg("The app's name as the user knows it, or its package name.")),
        required = listOf("app"),
        capability = Capability.APPS,
    ) { actions.openApp(args.string("app").trim()) }

    private val openUrl = tool(
        name = "open_url",
        description = "Opens a web link in the browser. Only http and https links can be opened.",
        schema = mapOf("url" to arg("The full link, starting with http:// or https://")),
        required = listOf("url"),
        capability = Capability.APPS,
    ) {
        val url = args.string("url").trim()
        val uri = try { URI(url) } catch (_: Exception) { null }
        val host = uri?.host
        if (uri == null || host.isNullOrBlank() || uri.scheme?.lowercase() !in setOf("http", "https")) {
            throw IllegalArgumentException("Only full http:// and https:// links can be opened")
        }
        actions.openUrl(url)
    }

    private val share = tool(
        name = "share",
        description = "Opens the share sheet with text, so the user can send it to another app.",
        schema = mapOf(
            "text" to arg("What to share.", maxLength = 10_000),
            "subject" to arg("A subject line, for apps that show one.", optional = true, maxLength = 200),
        ),
        required = listOf("text"),
        capability = Capability.APPS,
    ) { actions.share(args.string("text"), args.optionalString("subject")) }

    private val setAlarm = tool(
        name = "set_alarm",
        description = "Sets an alarm in the clock app for the next time this time of day comes round.",
        schema = mapOf(
            "hour" to int("Hour of the day, 0 to 23.", 0..23),
            "minute" to int("Minute of the hour, 0 to 59.", 0..59),
            "label" to arg("A few words shown with the alarm.", optional = true, maxLength = 100),
        ),
        required = listOf("hour", "minute"),
        capability = Capability.ALARMS,
    ) { actions.setAlarm(args.int("hour"), args.int("minute"), args.optionalString("label")) }

    private val startTimer = tool(
        name = "start_timer",
        description = "Starts a timer in the clock app.",
        schema = mapOf(
            "seconds" to int("How long, in seconds; up to a day (86400).", 1..86_400),
            "label" to arg("A few words shown with the timer.", optional = true, maxLength = 100),
        ),
        required = listOf("seconds"),
        capability = Capability.ALARMS,
    ) { actions.startTimer(args.int("seconds"), args.optionalString("label")) }

    private val notify = tool(
        name = "notify",
        description = "Posts a notification, for something the user should see later or when the screen is off.",
        schema = mapOf(
            "title" to arg("A short title.", maxLength = 100),
            "text" to arg("One or two sentences.", maxLength = 500),
        ),
        required = listOf("title", "text"),
        capability = Capability.ALERTS,
    ) { actions.notify(args.string("title").trim(), args.string("text").trim()) }

    private val clipboardGet = tool(
        name = "clipboard_get",
        description = "Reads what the user copied most recently.",
        schema = emptyMap(),
        required = emptyList(),
        capability = Capability.CLIPBOARD,
    ) { actions.clipboardRead() }

    private val clipboardSet = tool(
        name = "clipboard_set",
        description = "Puts text on the clipboard, ready for the user to paste somewhere.",
        schema = mapOf("text" to arg("The text to copy.", maxLength = 10_000)),
        required = listOf("text"),
        capability = Capability.CLIPBOARD,
    ) { actions.clipboardWrite(args.string("text")) }

    private val torch = tool(
        name = "flashlight",
        description = "Switches the flashlight on or off.",
        schema = mapOf("on" to mapOf("type" to "boolean", "description" to "True to switch it on, false to switch it off.")),
        required = listOf("on"),
        capability = Capability.FLASHLIGHT,
    ) { actions.setTorch(args.boolean("on")) }

    private val vibrate = tool(
        name = "vibrate",
        description = "Vibrates the phone briefly, to get the user's attention.",
        schema = mapOf("milliseconds" to int("How long; default 300, at most 2000.", 1..2000)),
        required = emptyList(),
        capability = Capability.FEEDBACK,
    ) { actions.vibrate(args.optionalInt("milliseconds") ?: 300) }

    private val listFiles = tool(
        name = "list_files",
        description = "Lists the agent's workspace, a folder only this agent writes to, or one folder in it.",
        schema = mapOf("path" to arg("A folder inside the workspace; empty for the workspace itself.", optional = true)),
        required = emptyList(),
        capability = Capability.FILES,
    ) { workspace.list(args.optionalString("path").orEmpty()) }

    private val readFile = tool(
        name = "read_file",
        description = "Reads a text file from the agent's workspace, a part at a time.",
        schema = mapOf(
            "path" to arg("The file inside the workspace."),
            "offset" to int("The character to start from; 0 for the start of the file.", 0..10_000_000),
            "max_chars" to int("How much to read at most; default 4000, at most 20000.", 1..20_000),
        ),
        required = listOf("path"),
        capability = Capability.FILES,
    ) { workspace.read(args.string("path"), args.optionalInt("offset") ?: 0, args.optionalInt("max_chars") ?: 4000) }

    private val writeFile = tool(
        name = "write_file",
        description = "Writes a text file into the agent's workspace, replacing what was there unless asked to append.",
        schema = mapOf(
            "path" to arg("The file inside the workspace; folders on the way are made."),
            "content" to arg("The text to write.", maxLength = Workspace.MAX_WRITE_BYTES / 2),
            "append" to mapOf("type" to "boolean", "description" to "True to add to the end of an existing file."),
        ),
        required = listOf("path", "content"),
        capability = Capability.FILES,
    ) { workspace.write(args.string("path"), args.string("content"), args.optionalBoolean("append") ?: false) }

    private val deviceInfo = tool(
        name = "get_device_info",
        description = "Describes this phone: model, Android version, language, time zone and battery.",
        schema = emptyMap(),
        required = emptyList(),
        capability = Capability.FEEDBACK,
    ) { actions.deviceInfo() }

    private val askUser = tool(
        name = "ask_user",
        description = "Asks the user a question and returns the answer. Use it when the task is unclear, " +
            "or when a choice is theirs to make. Offer options when there is a fixed set of answers.",
        schema = mapOf(
            "question" to arg("The question, in a sentence.", maxLength = 500),
            "options" to mapOf(
                "type" to "array",
                "items" to mapOf("type" to "string"),
                "description" to "Two to four answers the user can pick from.",
            ),
        ),
        required = listOf("question"),
        // One at a time: two questions on screen at once would be answered blindly.
        sequential = true,
        capability = Capability.FEEDBACK,
    ) {
        val options = if (args.contains("options")) args.stringList("options") else emptyList()
        if (options.size in 1..1 || options.size > 4) {
            throw IllegalArgumentException("Give either no options, or two to four of them")
        }
        val question = args.string("question").trim()
        // From the screen, as before; and from what the user types meanwhile, so that a dialog nobody is looking at does not hold the run.
        val asked = if (questions != null) {
            questions.ask({ guard.askUser(question, options) }) { guard.dismissQuestion() }
        } else {
            guard.askUser(question, options)
        }
        asked ?: NO_ANSWER
    }

    /** Every device tool, in the order they are offered to the model. */
    val all: List<AgentTool> by lazy {
        listOf(openApp, openUrl, share, setAlarm, startTimer, notify, clipboardGet, clipboardSet, torch, vibrate, listFiles, readFile, writeFile, deviceInfo, askUser)
    }

    private fun tool(
        name: String,
        description: String,
        schema: Map<String, Any?>,
        required: List<String>,
        capability: Capability,
        sequential: Boolean = false,
        run: suspend ToolCallContext.() -> String,
    ): AgentTool {
        val body: Map<String, Any?> = buildMap {
            put("type", "object")
            put("properties", schema)
            put("required", required)
            put("additionalProperties", false)
        }
        return AgentTool(
            name = name,
            label = name,
            description = description,
            parameters = AgentJson.write(body),
            executionMode = if (sequential) ToolExecutionMode.SEQUENTIAL else ToolExecutionMode.PARALLEL,
        ) {
            guard.require(capability)
            val text = run().trim()
            AgentToolResult.text(text.ifEmpty { "Done." })
        }
    }

    private fun arg(description: String, optional: Boolean = false, maxLength: Int = 0): Map<String, Any?> = buildMap {
        put("type", "string")
        put("description", description)
        if (maxLength > 0) put("maxLength", maxLength)
        if (!optional) put("minLength", 1)
    }

    private fun int(description: String, range: IntRange): Map<String, Any?> = buildMap {
        put("type", "integer")
        put("description", description)
        put("minimum", range.first)
        put("maximum", range.last)
    }

    private companion object {
        const val NO_ANSWER = "(The user did not answer.)"
    }
}
